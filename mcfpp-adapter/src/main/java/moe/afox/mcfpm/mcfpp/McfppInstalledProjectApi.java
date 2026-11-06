package moe.afox.mcfpm.mcfpp;

import java.util.Map;

/** JDK-only entry point for compiler hosts with a different Kotlin compiler version. */
public final class McfppInstalledProjectApi {
    private McfppInstalledProjectApi() { }

    /** Reads an installed lock graph and cache offline; never resolves or updates the lockfile. */
    public static Map<String, Object> prepare(Map<String, Object> input) {
        return InstalledProjectBridge.prepare(input);
    }
}
