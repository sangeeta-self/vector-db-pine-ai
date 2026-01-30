package com.org.mistralest.service;

import com.org.mistralest.dto.records.PineconeMatch;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class PineconeVectorService {

    private final WebClient webClient;
    private final ObjectMapper mapper = new ObjectMapper();

    public PineconeVectorService(
            WebClient.Builder builder,
            @Value("${pinecone.api.key}") String apiKey,
            @Value("${pinecone.host}") String host
    ) {
        this.webClient = builder
                .baseUrl(host)
                .defaultHeader("Api-Key", apiKey)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
    }

    /** RAG retrieval */
    public List<PineconeMatch> search(float[] vector, String methodology,int topK) {

        Map<String, Object> body = Map.of(
                "vector", vector,
                "topK", topK,
                "includeMetadata", true,
                "filter", Map.of(
                        "methodology", Map.of("$eq", methodology),
                        "total_hours", Map.of("$exists", true),
                        "doc_name", Map.of("$exists", true)
                )
        );

        Map<String, Object> response =
                webClient.post()
                        .uri("/query")
                        .bodyValue(body)
                        .retrieve()
                        .bodyToMono(Map.class)
                        .block();

        if (response == null) {
            return List.of();
        }
        Object matchesObj = response.get("matches");
        if (!(matchesObj instanceof List<?> matches)) {
            return List.of();
        }
        return matches.stream()
                .filter(m -> m instanceof Map)
                .map(m -> (Map<String, Object>) m)
                .map(this::toMatch)
                .collect(Collectors.toList());
    }



    /** Store estimation summary */
    public void upsert(float[] vector,String methodology,Map<String, Object> estimationJson,String markdownSummary,
                        String originalFileName,
                        int totalHours,
                        int riskScore,
                        int timelineWeeks){
        String id = UUID.randomUUID().toString();
        String summary = markdownSummary.length() > 5000
                ? markdownSummary.substring(0, 5000)
                : markdownSummary;

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("methodology", methodology);
        metadata.put("summary", summary);
        metadata.put("doc_name", originalFileName);
        metadata.put("created_at", System.currentTimeMillis());
        // CORE NUMERIC SIGNALS (for variance & confidence)
         if (totalHours > 0) {
            metadata.put("total_hours", totalHours);
        }
        if (riskScore > 0) {
            metadata.put("risk_score", riskScore);
        }
        if (timelineWeeks > 0) {
            metadata.put("timeline_weeks", timelineWeeks);
        }
        // MODULE-WISE HOURS (future comparison)
         try {
            Object effortObj = estimationJson.get("effort");
            if (effortObj instanceof List<?> effortList) {
                for (Object e : effortList) {
                    if (e instanceof Map<?, ?> eff) {
                        Object moduleObj = eff.get("module");
                        Object totalObj = eff.get("total");
                        if (moduleObj != null && totalObj instanceof Number) {
                            String key =
                                    "module_" +
                                            moduleObj.toString()
                                                    .replaceAll("[^a-zA-Z0-9]", "_")
                                                    .toLowerCase() +
                                            "_hours";
                            metadata.put(key, ((Number) totalObj).intValue());
                        }
                    }
                }
            }
        } catch (Exception ex) {
            System.err.println("Failed to extract module_hours: " + ex.getMessage());
        }
        // Pinecone upsert
        Map<String, Object> vectorObj = Map.of(
                "id", id,
                "values", vector,
                "metadata", metadata
        );
        Map<String, Object> body = Map.of(
                "vectors", List.of(vectorObj)
        );
        System.out.println("UPSERT metadata = " + metadata);
        webClient.post()
                .uri("/vectors/upsert")
                .bodyValue(body)
                .retrieve()
                .bodyToMono(Void.class)
                .block();
    }



    /* =========================================================
         INTERNAL MAPPER
       ========================================================= */

    private PineconeMatch toMatch(Map<String, Object> raw) {

        PineconeMatch m = new PineconeMatch();
        m.setId((String) raw.get("id"));
        m.setScore(((Number) raw.get("score")).floatValue());
        m.setMetadata((Map<String, Object>) raw.get("metadata"));
        return m;
    }
}

