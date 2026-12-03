import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Helper for applying/clearing OS-level network emulation via Linux `tc netem`
 * when running with root privileges. On Windows, reports that built-in tc is
 * unavailable and recommends WinDivert/Clumsy or the in-app RDT fault injector.
 */
public final class OsNetemController {
    private OsNetemController() {}

    public static boolean isLinux() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("linux");
    }

    public static boolean isWindows() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("win");
    }

    public static boolean isRootOnLinux() {
        if (!isLinux()) {
            return false;
        }
        try {
            Process p = new ProcessBuilder("id", "-u").redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line = br.readLine();
                p.waitFor();
                return "0".equals(line != null ? line.trim() : "");
            }
        } catch (Exception e) {
            return false;
        }
    }

    public static String applyNetem(String iface, NetworkConditions cond) throws Exception {
        if (!isLinux()) {
            throw new UnsupportedOperationException("OS-level tc netem is only available on Linux.");
        }
        if (iface == null || iface.isBlank() || !iface.matches("[a-zA-Z0-9._-]+")) {
            throw new IllegalArgumentException("Invalid interface name: " + iface);
        }

        List<String> cmd = new ArrayList<>();
        cmd.add("tc");
        cmd.add("qdisc");
        cmd.add("replace");
        cmd.add("dev");
        cmd.add(iface);
        cmd.add("root");
        cmd.add("netem");

        long avgDelay = (cond.getMinDelayMs() + cond.getMaxDelayMs()) / 2;
        long jitter = Math.max(0, (cond.getMaxDelayMs() - cond.getMinDelayMs()) / 2);
        if (avgDelay > 0 || jitter > 0) {
            cmd.add("delay");
            cmd.add(avgDelay + "ms");
            if (jitter > 0) {
                cmd.add(jitter + "ms");
            }
        }
        if (cond.getLossRate() > 0) {
            cmd.add("loss");
            cmd.add(String.format(Locale.US, "%.2f%%", cond.getLossRate() * 100.0));
        }
        if (cond.getDuplicationRate() > 0) {
            cmd.add("duplicate");
            cmd.add(String.format(Locale.US, "%.2f%%", cond.getDuplicationRate() * 100.0));
        }
        if (cond.getCorruptionRate() > 0) {
            cmd.add("corrupt");
            cmd.add(String.format(Locale.US, "%.2f%%", cond.getCorruptionRate() * 100.0));
        }

        return runProcess(cmd);
    }

    public static String resetNetem(String iface) throws Exception {
        if (!isLinux()) {
            return "Not on Linux";
        }
        if (iface == null || iface.isBlank() || !iface.matches("[a-zA-Z0-9._-]+")) {
            throw new IllegalArgumentException("Invalid interface name: " + iface);
        }
        List<String> cmd = List.of("tc", "qdisc", "del", "dev", iface, "root");
        return runProcess(cmd);
    }

    private static String runProcess(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (!out.isEmpty()) out.append("\n");
                out.append(line);
            }
        }
        int code = p.waitFor();
        if (code != 0) {
            throw new IllegalStateException("Command `" + String.join(" ", cmd) + "` exited " + code + ": " + out);
        }
        return out.toString();
    }
}
