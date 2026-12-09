package de.mdua.app;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

public record AnalysisOptions(Optional<Path> userSettings, List<String> activeProfiles,
                              List<String> inactiveProfiles, boolean offline, boolean refresh,
                              Optional<Path> localRepository) {
    public static final AnalysisOptions DEFAULT = new AnalysisOptions(Optional.empty(), List.of(), List.of(),
            false, false, Optional.empty());

    public AnalysisOptions(Optional<Path> userSettings, List<String> activeProfiles,
            List<String> inactiveProfiles, boolean offline, boolean refresh) {
        this(userSettings, activeProfiles, inactiveProfiles, offline, refresh, Optional.empty());
    }

    public AnalysisOptions {
        activeProfiles = List.copyOf(activeProfiles);
        inactiveProfiles = List.copyOf(inactiveProfiles);
    }
}
