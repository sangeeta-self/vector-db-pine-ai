package com.org.mistralest.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.org.mistralest.dto.records.PineconeMatch;
import com.org.mistralest.dto.response.EstimationResponse;
import com.org.mistralest.util.DocumentTextExtractor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class EstimationService {

    @Value("classpath:prompts/estimation_prompt.txt")
    private Resource promptResource;

    private final ChatClient chatClient;
    private final ObjectMapper mapper;
    private final FileHistoryService fileHistoryService;
    private final EmbeddingService embeddingService;
    private final PineconeVectorService pineconeService;

    private final Logger log = LoggerFactory.getLogger(getClass());

    public EstimationService(ChatClient chatClient, ObjectMapper mapper, FileHistoryService fileHistoryService, EmbeddingService embeddingService, PineconeVectorService pineconeService) {
        this.chatClient = chatClient;
        this.mapper = mapper;
        this.fileHistoryService = fileHistoryService;
        this.embeddingService = embeddingService;
        this.pineconeService = pineconeService;
    }

    public EstimationResponse generateHistory(String filePath) throws Exception {
        String brd = DocumentTextExtractor.extractText(filePath);
        // 1. Extract filename from absolute path
        String fileName = fileHistoryService.getFileNameFromPath(filePath);
        // 2. Extract methodology from filename
        String methodology = fileHistoryService.extractMethodologyFromFileName(fileName);
        float[] embedding = embeddingService.embed(brd);

        List<PineconeMatch> history =
                pineconeService.search(embedding, methodology, 3);

        String historicalContext = buildHistoricalContext(history);

        String prompt = buildPrompt(brd, methodology, historicalContext);

        return generate(prompt);

    }

    // primary entrypoint used by controller
    public EstimationResponse generateEstimation(MultipartFile file, String methodology) throws Exception {
        //Extract BRD
        String brd = DocumentTextExtractor.extractText(file);
        //Create embedding
        float[] embedding = embeddingService.embed(brd);
        //Fetch historical context (RAG)
        List<PineconeMatch> history = pineconeService.search(embedding, methodology, 3);
        String historicalContext = buildHistoricalContext(history);
        //Build prompt with history
        String prompt = buildPrompt(brd, methodology, historicalContext);
        //Generate estimation (AI)
        EstimationResponse response = generate(prompt, history);
        // DERIVE CURRENT SIGNALS (for learning + comparison)
        int totalHours = 0;
        Object effortObj = response.getJson().get("effort");
        if (effortObj instanceof List<?> effortList) {
            for (Object e : effortList) {
                if (e instanceof Map<?, ?> eff) {
                    Object t = eff.get("total");
                    if (t instanceof Number) {
                        totalHours += ((Number) t).intValue();
                    }
                }
            }
        }
        // Simple risk heuristic (can evolve later)
        int riskScore;
        if (totalHours > 1800) {
            riskScore = 3; // High
        } else if (totalHours > 1200) {
            riskScore = 2; // Medium
        } else {
            riskScore = 1; // Low
        }
        // Timeline (derive from timeline section)
        int timelineWeeks = 0;
        Object timelineObj = response.getJson().get("timeline");
        if (timelineObj instanceof List<?> timelineList) {
            for (Object t : timelineList) {
                if (t instanceof Map<?, ?> phase) {
                    Object w = phase.get("duration_weeks");
                    if (w instanceof Number) {
                        timelineWeeks += ((Number) w).intValue();
                    }
                }
            }
        }
        //Store into Pinecone (learning loop)
        pineconeService.upsert(
                embedding,
                methodology,
                response.getJson(),
                response.getMarkdown(),
                file.getOriginalFilename(),
                totalHours,
                riskScore,
                timelineWeeks
        );

        return response;
    }

    // new: replace methodology placeholder in template (if present)
    private String buildPrompt(String brd) {
        try {
            String template = new String(
                    promptResource.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8
            );
            return template.replace("{{BRD}}", brd);
        } catch (Exception e) {
            throw new RuntimeException("Failed to load prompt template", e);
        }
    }

    private String buildPrompt(String brd, String methodology, String historicalContext) {
        String template = buildPrompt(brd);
        template = template.replace("{{METHODOLOGY}}", methodology);
        if (template.contains("{{HISTORICAL_CONTEXT}}")) {
            template = template.replace("{{HISTORICAL_CONTEXT}}", historicalContext);
        } else {
            template += "\n\n### Historical Estimation Context\n"
                    + historicalContext + "\n";
        }
        return template;
    }

    public EstimationResponse generate(String prompt,List<PineconeMatch> history) throws Exception {
        String response = chatClient.prompt().user(prompt).call().content();
        if (response == null || response.isBlank()) {
            throw new IllegalStateException("Empty response received from AI");
        }
        String jsonBlock = extractJsonBlock(response);
        Map<String, Object> json = mapper.readValue(jsonBlock, Map.class);
        // Numeric correctness
        reconcileWbsAndEffort(json);
        validateTimeline(json);
        // ADD HERE (optional enrichment)
        computeHistoricalVarianceAndConfidence(json, history);
        System.out.println("Historical variance  ******* = " + json.get("historical_variance"));
        System.out.println("Confidence ***** = " + json.get("confidence"));
        int idx = response.indexOf(jsonBlock);
        String markdown = idx >= 0 ? response.substring(0, idx).trim() : "";
        return new EstimationResponse(markdown, json);
    }

    @SuppressWarnings("unchecked")
    private void computeHistoricalVarianceAndConfidence(Map<String, Object> json,List<PineconeMatch> history) {
        if (history == null || history.isEmpty()) return;
        //CURRENT VALUES
        int currentTotal = 0;
        Map<String, Integer> currentModules = new HashMap<>();
        Object effortObj = json.get("effort");
        if (effortObj instanceof List<?> effortList) {
            for (Object e : effortList) {
                if (e instanceof Map<?, ?> eff) {
                    Object t = eff.get("total");
                    Object m = eff.get("module");
                    if (t instanceof Number && m != null) {
                        int hrs = ((Number) t).intValue();
                        currentTotal += hrs;
                        currentModules.put(String.valueOf(m), hrs);
                    }
                }
            }
        }
        if (currentTotal <= 0) return;

        Integer currentRisk = (Integer) json.get("risk_score");
        Integer currentTimeline = (Integer) json.get("timeline_weeks");

    /* =====================================================
      HISTORICAL COLLECTION
       ===================================================== */

        List<Integer> histTotals = new ArrayList<>();
        List<Integer> histRisks = new ArrayList<>();
        List<Integer> histTimelines = new ArrayList<>();
        Map<String, List<Integer>> histModules = new HashMap<>();

        List<Map<String, Object>> referenceProjects = new ArrayList<>();

        for (PineconeMatch match : history) {
            Map<String, Object> md = match.getMetadata();
            if (md == null) continue;

            if (md.get("total_hours") instanceof Number th) {
                histTotals.add(th.intValue());
                referenceProjects.add(Map.of(
                        "doc_name", md.getOrDefault("doc_name", "Unknown"),
                        "total_hours", th.intValue()
                ));
            }

            if (md.get("risk_score") instanceof Number r)
                histRisks.add(r.intValue());

            if (md.get("timeline_weeks") instanceof Number tw)
                histTimelines.add(tw.intValue());

            for (String key : md.keySet()) {
                if (key.startsWith("module_") && key.endsWith("_hours")) {
                    String module =
                            key.replace("module_", "")
                                    .replace("_hours", "")
                                    .replace("_", " ");
                    histModules
                            .computeIfAbsent(module, k -> new ArrayList<>())
                            .add(((Number) md.get(key)).intValue());
                }
            }
        }

        if (histTotals.isEmpty()) return;

    /* =====================================================
       HISTORICAL VARIANCE (EFFORT)
       ===================================================== */

        double avgEffort = histTotals.stream().mapToInt(i -> i).average().orElse(0);
        double effortVarPct = ((currentTotal - avgEffort) / avgEffort) * 100;

        String effortDirection =
                effortVarPct > 0 ? "higher" :
                        effortVarPct < 0 ? "lower" : "equal";

        json.put("historical_variance", Map.of(
                "reference_projects_count", referenceProjects.size(),
                "reference_projects", referenceProjects,
                "historical_avg_hours", Math.round(avgEffort),
                "current_estimate_hours", currentTotal,
                "variance_percent", Math.round(effortVarPct * 10) / 10.0,
                "direction", effortDirection
        ));

    /* =====================================================
        MODULE-WISE VARIANCE
       ===================================================== */

        List<Map<String, Object>> moduleVariance = new ArrayList<>();

        for (String module : currentModules.keySet()) {
            List<Integer> hist = histModules.get(module.toLowerCase());
            if (hist == null || hist.isEmpty()) continue;

            double avg = hist.stream().mapToInt(i -> i).average().orElse(0);
            int cur = currentModules.get(module);
            double pct = ((cur - avg) / avg) * 100;

            moduleVariance.add(Map.of(
                    "module", module,
                    "historical_avg_hours", Math.round(avg),
                    "current_hours", cur,
                    "variance_percent", Math.round(pct * 10) / 10.0,
                    "direction", pct > 0 ? "higher" : pct < 0 ? "lower" : "equal"
            ));
        }

        if (!moduleVariance.isEmpty()) {
            json.put("module_variance", moduleVariance);
        }

    /* =====================================================
        RISK VARIANCE
       ===================================================== */

        if (currentRisk != null && !histRisks.isEmpty()) {
            double avgRisk = histRisks.stream().mapToInt(i -> i).average().orElse(0);

            json.put("risk_variance", Map.of(
                    "historical_avg_risk", Math.round(avgRisk * 10) / 10.0,
                    "current_risk", currentRisk,
                    "direction", currentRisk > avgRisk ? "higher" :
                            currentRisk < avgRisk ? "lower" : "equal"
            ));
        }

    /* =====================================================
       TIMELINE VARIANCE + CONFIDENCE
       ===================================================== */

        String timelineExplanation = "Timeline aligns with historical delivery patterns.";

        if (currentTimeline != null && !histTimelines.isEmpty()) {
            double avgTimeline = histTimelines.stream().mapToInt(i -> i).average().orElse(0);

            String dir =
                    currentTimeline > avgTimeline ? "longer" :
                            currentTimeline < avgTimeline ? "shorter" : "same";

            timelineExplanation =
                    "Estimated delivery timeline is " + dir +
                            " compared to similar historical projects.";

            json.put("timeline_variance", Map.of(
                    "historical_avg_weeks", Math.round(avgTimeline),
                    "current_weeks", currentTimeline,
                    "direction", dir
            ));
        }

    /* =====================================================
        CONFIDENCE + UI EXPLANATION
       ===================================================== */

        double absEffort = Math.abs(effortVarPct);
        String level;
        String reason;

        if (absEffort <= 10) {
            level = "High";
            reason = "Estimate closely aligns with similar historical projects.";
        } else if (absEffort <= 25) {
            level = "Medium";
            reason = "Moderate deviation observed compared to historical benchmarks.";
        } else {
            level = "Low";
            reason = "Significant deviation from historical estimates.";
        }

        json.put("confidence", Map.of(
                "level", level,
                "reason", reason
        ));

        json.put("ui_explanation",
                "This estimate was compared against " + referenceProjects.size() +
                        " similar historical projects. " + timelineExplanation);
    }


    public EstimationResponse generate(String prompt) throws Exception {

        String response = chatClient.prompt().user(prompt).call().content();

        if (response == null || response.isBlank()) {
            throw new IllegalStateException("Empty response received from AI");
        }

        String jsonBlock = extractJsonBlock(response);
        Map<String, Object> json = mapper.readValue(jsonBlock, Map.class);

        reconcileWbsAndEffort(json);
        validateTimeline(json);
        int idx = response.indexOf(jsonBlock);
        String markdown = idx >= 0 ? response.substring(0, idx).trim() : "";

        return new EstimationResponse(markdown, json);
    }


    /* ===================== RAG HELPERS ===================== */

    private String buildHistoricalContext(List<PineconeMatch> matches) {

        if (matches == null || matches.isEmpty()) {
            return "No similar historical estimations available.";
        }

        StringBuilder sb = new StringBuilder();
        int i = 1;

        for (PineconeMatch m : matches) {
            sb.append("Example ").append(i++).append(":\n");
            sb.append("• Methodology: ").append(m.getMetadata().get("methodology")).append("\n");
            sb.append("• Summary: ").append(m.getMetadata().get("summary")).append("\n\n");
        }
        return sb.toString();
    }



    /**
     * Ensures each module present in "effort" has a corresponding WBS and that:
     *   sum(tasks.estimate_hours) == effort.total
     * If mismatch, this method adjusts effort.total to match the WBS sum (server-side canonicalization).
     */
    @SuppressWarnings("unchecked")
    private void reconcileWbsAndEffort(Map<String, Object> json) {

        // -------------------------------
        // 1. Build WBS totals per module
        // -------------------------------
        List<Map<String, Object>> wbsList =
                (List<Map<String, Object>>) json.get("wbs");

        Map<String, Integer> wbsSumByModule = new HashMap<>();

        if (wbsList != null) {
            for (Map<String, Object> module : wbsList) {

                String moduleName = String.valueOf(module.get("module"));
                int sum = 0;

                Object tasksObj = module.get("tasks");
                if (tasksObj instanceof List<?>) {
                    for (Object t : (List<?>) tasksObj) {
                        if (t instanceof Map<?, ?> task) {

                            Object hrsObj = task.get("estimate_hours");
                            int hrs = (hrsObj instanceof Number)
                                    ? ((Number) hrsObj).intValue()
                                    : 0;

                            sum += hrs;
                        }
                    }
                }
                wbsSumByModule.put(moduleName, sum);
            }
        }

        // -------------------------------
        // 2. Reconcile effort totals
        // -------------------------------
        List<Map<String, Object>> effortList =
                (List<Map<String, Object>>) json.get("effort");

        if (effortList != null) {
            for (Map<String, Object> effort : effortList) {

                String moduleName = String.valueOf(effort.get("module"));

                int fe = getInt(effort.get("fe"));
                int be = getInt(effort.get("be"));
                int qa = getInt(effort.get("qa"));
                int uiux = getInt(effort.get("uiux"));
                int devops = getInt(effort.get("devops"));

                // Normalize from components first
                int computedFromComponents = fe + be + qa + uiux + devops;
                effort.put("total", computedFromComponents);

                // WBS is authoritative if present
                Integer wbsSum = wbsSumByModule.get(moduleName);
                if (wbsSum != null && wbsSum != computedFromComponents) {
                    effort.put("total", wbsSum);
                    effort.put("note", "Effort total aligned to WBS task estimates");
                }
            }
        }

        // -------------------------------------------------------
        // 3. Ensure every effort module exists in WBS (fallback)
        // -------------------------------------------------------
        Set<String> effortModules = new HashSet<>();
        if (effortList != null) {
            for (Map<String, Object> e : effortList) {
                effortModules.add(String.valueOf(e.get("module")));
            }
        }

        if (wbsList == null) {
            wbsList = new ArrayList<>();
            json.put("wbs", wbsList);
        }

        Set<String> wbsModules = new HashSet<>();
        for (Map<String, Object> m : wbsList) {
            wbsModules.add(String.valueOf(m.get("module")));
        }

        for (String mod : effortModules) {
            if (!wbsModules.contains(mod)) {
                for (Map<String, Object> e : effortList) {
                    if (mod.equals(String.valueOf(e.get("module")))) {

                        int total = getInt(e.get("total"));

                        Map<String, Object> fallback = new HashMap<>();
                        fallback.put("module", mod);

                        Map<String, Object> task = new HashMap<>();
                        task.put("task", "Implementation (auto-generated WBS)");
                        task.put("estimate_hours", total);
                        task.put("owner_role", "TBD");

                        fallback.put("tasks", List.of(task));
                        wbsList.add(fallback);
                        break;
                    }
                }
            }
        }
    }


    private int getInt(Object o) {
        return (o instanceof Number) ? ((Number) o).intValue() : 0;
    }



    @SuppressWarnings("unchecked")
    private void validateTimeline(Map<String, Object> json) {

        List<Map<String, Object>> effort =
                (List<Map<String, Object>>) json.get("effort");
        List<Map<String, Object>> timeline =
                (List<Map<String, Object>>) json.get("timeline");
        List<Map<String, Object>> resources =
                (List<Map<String, Object>>) json.get("resources");

        int totalHours = effort.stream()
                .mapToInt(e -> ((Number) e.get("total")).intValue())
                .sum();

        int totalWeeks = timeline.stream()
                .mapToInt(t -> ((Number) t.get("duration_weeks")).intValue())
                .sum();

        int totalPeople = resources.stream()
                .mapToInt(r -> ((Number) r.get("count")).intValue())
                .sum();

        int capacity = totalPeople * totalWeeks * 40;


        if (capacity < totalHours * 0.8) {
            throw new IllegalStateException(
                    "Timeline under-allocated: effort=" + totalHours +
                            "h, capacity=" + capacity + "h"
            );
        }
    }


    private String extractFencedJson(String text) {
        Pattern fence = Pattern.compile("(?is)```json\\s*(\\{.*?\\})\\s*```");
        Matcher m = fence.matcher(text);
        if (m.find()) {
            return m.group(1).trim();
        }
        Pattern fence2 = Pattern.compile("(?is)```\\s*(\\{.*?\\})\\s*```");
        Matcher m2 = fence2.matcher(text);
        if (m2.find()) {
            return m2.group(1).trim();
        }
        return null;
    }

    /**
     * Find the first balanced JSON object by scanning for '{' and matching braces.
     */
    private String findFirstBalancedJson(String s) {
        int start = s.indexOf('{');
        if (start < 0) return null;
        int depth = 0;
        boolean inString = false;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' && s.charAt(i - 1 >= 0 ? i - 1 : 0) != '\\') {
                inString = !inString;
            }
            if (inString) continue;
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return s.substring(start, i + 1).trim();
                }
            }
        }
        return null;
    }



    private String extractJsonBlock(String text) {
        if (text == null) return null;

        // prefer explicit separator
        int idx = text.indexOf("---JSON---");
        if (idx >= 0) {
            String after = text.substring(idx + "---JSON---".length());
            String fenced = extractFencedJson(after);
            if (fenced != null) return fenced;
            String firstJson = findFirstBalancedJson(after);
            if (firstJson != null) return firstJson;
        }

        // fenced anywhere
        String fenced = extractFencedJson(text);
        if (fenced != null) return fenced;

        // dashed "JSON" separator
        Pattern sepPattern = Pattern.compile("(?im)^\\s*-{3,}\\s*JSON\\s*-{0,}\\s*$");
        Matcher mSep = sepPattern.matcher(text);
        if (mSep.find()) {
            int after = mSep.end();
            String afterText = text.substring(after);
            String fenced2 = extractFencedJson(afterText);
            if (fenced2 != null) return fenced2;
            String firstJson2 = findFirstBalancedJson(afterText);
            if (firstJson2 != null) return firstJson2;
            String trimmed = afterText.trim();
            if (trimmed.startsWith("{")) return findFirstBalancedJson(trimmed);
        }

        // fallback
        return findFirstBalancedJson(text);
    }

}
