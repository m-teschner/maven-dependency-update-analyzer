package de.mdua.app;

public record AnalysisProgress(Stage stage, int processed) {
    public enum Stage {
        DISCOVERY, MODELS, RESOLUTION, REFERENCES, CORRELATION, MAVEN_TREE
    }
}
