package top.mcfpp.api.library;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Contract fixture only; does not import, bind or compile MCFPP libraries. */
public final class LibraryCompilerApi {
    public static int version = 1;
    public static String mode = "success";
    public static boolean failClose;
    public static int opened;
    public static int closed;
    public static Map<String, Object> request;

    public static void reset() {
        version = 1;
        mode = "success";
        failClose = false;
        opened = 0;
        closed = 0;
        request = null;
    }

    public static int apiVersion() { return version; }

    public static Map<String, Object> capabilities() {
        return Map.of("apiVersion", version, "formats", List.of(1),
                "semantics", List.of("mcfpp.source/1"), "runtimeAbis", List.of("mcfpp.runtime/1"),
                "minimumJava", 17);
    }

    public static AutoCloseable openSession(Map<String, Object> input) {
        request = Map.copyOf(input);
        opened++;
        return new Session();
    }

    public static Map<String, Object> compile(AutoCloseable session) {
        if (!(session instanceof Session)) throw new IllegalArgumentException("Foreign session");
        if (mode.equals("throw")) throw new IllegalStateException("fixture compile failure");
        boolean success = !mode.equals("failure");
        List<Map<String, Object>> diagnostics = success ? List.of() : List.of(Map.of(
                "code", "LIB_BODY_UNSUPPORTED", "severity", "error", "message", "fixture body unsupported",
                "coordinate", "test:a", "version", "1.0.0", "classifier", "mcfpp", "record", 7L));
        int libraries = ((List<?>) request.get("libraries")).size();
        Path output = ((Path) request.get("configuration")).resolveSibling("output");
        return Map.of("success", success, "loadedLibraries", success ? libraries : 0,
                "loadedModules", success ? libraries : 0, "compilerErrors", success ? 0 : 1,
                "diagnostics", diagnostics, "outputs", success ? List.of(Map.of("kind", "datapack", "path", output)) : List.of());
    }

    private static final class Session implements AutoCloseable {
        private boolean disposed;
        public void close() {
            if (disposed) return;
            disposed = true;
            closed++;
            if (failClose) throw new IllegalStateException("fixture close failure");
        }
    }
}
