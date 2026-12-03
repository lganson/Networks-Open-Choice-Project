package transport;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Helper for applying/clearing OS-level network emulation:
 * - Linux (root): built-in `tc netem` on the selected network interface.
 * - Windows (Administrator): `clumsy.exe` (WinDivert) via its CLI arguments,
 *   filtering specifically on the active RDT/TCP port.
 */
public final class OsNetemController {
    private static volatile Process activeClumsyProcess = null;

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

    public static boolean isAdminOnWindows() {
        if (!isWindows()) {
            return false;
        }
        try {
            Process p = new ProcessBuilder("net", "session").redirectErrorStream(true).start();
            int code = p.waitFor();
            return code == 0;
        } catch (Exception e) {
            return false;
        }
    }

    public static String findClumsyExe() {
        List<Path> candidates = new ArrayList<>();
        String userHome = System.getProperty("user.home", "");
        candidates.add(Paths.get("clumsy.exe"));
        candidates.add(Paths.get(userHome, "Downloads", "clumsy.exe"));
        candidates.add(Paths.get(userHome, "Desktop", "clumsy.exe"));
        candidates.add(Paths.get("C:\\tools\\clumsy\\clumsy.exe"));
        candidates.add(Paths.get("C:\\Program Files\\clumsy\\clumsy.exe"));

        // Also check Downloads/clumsy*/clumsy.exe
        File downloadsDir = Paths.get(userHome, "Downloads").toFile();
        if (downloadsDir.isDirectory()) {
            File[] subdirs = downloadsDir.listFiles(f -> f.isDirectory() && f.getName().toLowerCase(Locale.ROOT).startsWith("clumsy"));
            if (subdirs != null) {
                for (File sub : subdirs) {
                    candidates.add(new File(sub, "clumsy.exe").toPath());
                }
            }
        }

        for (Path p : candidates) {
            if (Files.isRegularFile(p)) {
                return p.toAbsolutePath().toString();
            }
        }
        return "";
    }

    public static void applyClumsy(String clumsyExePath, int port, NetworkConditions cond) throws Exception {
        if (!isWindows()) {
            throw new UnsupportedOperationException("Clumsy is only supported on Windows.");
        }
        if (clumsyExePath == null || clumsyExePath.isBlank() || !Files.isRegularFile(Paths.get(clumsyExePath))) {
            throw new IllegalArgumentException("clumsy.exe not found at: " + clumsyExePath);
        }

        stopClumsy();

        String filter = String.format(
                "(udp.DstPort == %d or udp.SrcPort == %d or tcp.DstPort == %d or tcp.SrcPort == %d)",
                port, port, port, port);

        List<String> cmd = new ArrayList<>();
        cmd.add(clumsyExePath);
        cmd.add("--filter");
        cmd.add(filter);

        long avgDelay = (cond.getMinDelayMs() + cond.getMaxDelayMs()) / 2;
        long jitterSpread = Math.max(0, cond.getMaxDelayMs() - cond.getMinDelayMs());

        if (avgDelay > 0) {
            cmd.add("--lag");
            cmd.add("on");
            cmd.add("--lag-outbound");
            cmd.add("on");
            cmd.add("--lag-inbound");
            cmd.add("off");
            cmd.add("--lag-time");
            cmd.add(String.valueOf(Math.min(3000, avgDelay)));
        }
        if (jitterSpread > 0) {
            cmd.add("--ood");
            cmd.add("on");
            cmd.add("--ood-outbound");
            cmd.add("on");
            cmd.add("--ood-inbound");
            cmd.add("off");
            cmd.add("--ood-chance");
            cmd.add("25.0");
        }
        if (cond.getLossRate() > 0) {
            cmd.add("--drop");
            cmd.add("on");
            cmd.add("--drop-outbound");
            cmd.add("on");
            cmd.add("--drop-inbound");
            cmd.add("off");
            cmd.add("--drop-chance");
            cmd.add(String.format(Locale.US, "%.1f", cond.getLossRate() * 100.0));
        }
        if (cond.getDuplicationRate() > 0) {
            cmd.add("--duplicate");
            cmd.add("on");
            cmd.add("--duplicate-outbound");
            cmd.add("on");
            cmd.add("--duplicate-inbound");
            cmd.add("off");
            cmd.add("--duplicate-chance");
            cmd.add(String.format(Locale.US, "%.1f", cond.getDuplicationRate() * 100.0));
        }
        if (cond.getCorruptionRate() > 0) {
            cmd.add("--tamper");
            cmd.add("on");
            cmd.add("--tamper-outbound");
            cmd.add("on");
            cmd.add("--tamper-inbound");
            cmd.add("off");
            cmd.add("--tamper-chance");
            cmd.add(String.format(Locale.US, "%.1f", cond.getCorruptionRate() * 100.0));
        }

        activeClumsyProcess = new ProcessBuilder(cmd).start();
    }

    public static void stopClumsy() {
        Process p = activeClumsyProcess;
        activeClumsyProcess = null;
        if (p != null && p.isAlive()) {
            p.destroy();
            try {
                if (!p.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                }
            } catch (InterruptedException ignored) {
                p.destroyForcibly();
            }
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
