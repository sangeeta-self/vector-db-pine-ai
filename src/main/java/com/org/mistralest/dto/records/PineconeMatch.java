package com.org.mistralest.dto.records;

import java.util.Map;

public class PineconeMatch {

    private String id;
    private float score;
    private Map<String, Object> metadata;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public float getScore() { return score; }
    public void setScore(float score) { this.score = score; }

    public Map<String, Object> getMetadata() { return metadata; }
    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
    }
}

