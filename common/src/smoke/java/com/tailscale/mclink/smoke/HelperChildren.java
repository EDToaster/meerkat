package com.tailscale.mclink.smoke;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.tailscale.mclink.LoaderPlatform;
import com.tailscale.mclink.NativeHelper;
import com.tailscale.mclink.Platform;
import com.tailscale.mclink.WorkerMain;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.tailscale.mclink.smoke.SmokeTest.check;

/** Find this game's workers and test stand-ins, never an arbitrary Java child. */
final class HelperChildren {
    private HelperChildren() {}

    static List<ProcessHandle> running() {
        return ProcessHandle.current().children().filter(ProcessHandle::isAlive)
                .filter(child -> isHelper(command(child))).toList();
    }

    static ProcessHandle only() {
        List<ProcessHandle> children = running();
        check(children.size() == 1, "exactly one helper process is running, found " + children.size());
        return children.getFirst();
    }

    private static boolean isHelper(List<String> command) {
        if (command.contains(WorkerMain.class.getName())) return true;
        // A script starts its interpreter with the script path as an argument.
        if (command.stream().anyMatch(arg -> arg.contains("mclink-helper-fake-"))) return true;
        String override = System.getenv(NativeHelper.OVERRIDE);
        return override != null && !override.isBlank() && command.contains(Path.of(override).toAbsolutePath().toString());
    }

    static List<String> command(ProcessHandle child) {
        // Linux can truncate ProcessHandle.Info before the end of a long classpath.
        if (Platform.current().os().equals("linux")) {
            try {
                return List.of(Files.readString(Path.of("/proc/" + child.pid() + "/cmdline")).split("\0"));
            } catch (IOException e) {
                if (!child.isAlive()) return List.of();
                throw new AssertionError("could not read the child's command line", e);
            }
        }
        ProcessHandle.Info info = child.info();
        List<String> command = new ArrayList<>();
        info.command().ifPresent(command::add);
        info.arguments().ifPresent(args -> command.addAll(List.of(args)));
        return command;
    }

    static void checkPackagedHost(LoaderPlatform loader) {
        List<String> command = command(only());
        String override = System.getenv(NativeHelper.OVERRIDE);
        if (override != null && !override.isBlank()) return;
        Platform platform = Platform.current();
        Path library = loader.gameDirectory().toAbsolutePath().resolve("meerkat").resolve(loader.modVersion())
                .resolve(platform.resourceDirectory()).resolve(platform.libraryName());
        check(Files.isRegularFile(library), "the library was extracted into the game directory");
        int main = command.indexOf(WorkerMain.class.getName());
        boolean hosting = main > 0 && command.size() == main + 3
                && Path.of(WorkerMain.decodeString(command.get(main + 1))).normalize().equals(library.normalize());
        if (hosting) {
            JsonArray arguments = JsonParser.parseString(WorkerMain.decodeString(command.get(main + 2))).getAsJsonArray();
            hosting = !arguments.isEmpty() && arguments.get(0).getAsString().equals("host");
        }
        check(hosting, "the child JVM is hosting with the packaged library");
    }
}
