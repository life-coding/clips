package dev.clipsplatform.data.ingest.metrics;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** UDP 커널 drop 카운터 읽기. 리눅스 /proc에서만 값이 있다(Go 구현의 UDPKernelDrops와 같다). */
public final class KernelDrops {

    private KernelDrops() {
    }

    /**
     * 로컬 포트에 묶인 UDP 소켓들의 커널 drop 누적. /proc/net/udp(6)의 마지막 칸이 소켓별 drops다. 모르면 -1.
     */
    public static long udp(int port) {
        String want = ":%04X".formatted(port);
        long total = 0;
        boolean found = false;
        for (String file : List.of("/proc/net/udp", "/proc/net/udp6")) {
            List<String> lines;
            try {
                lines = Files.readAllLines(Path.of(file), StandardCharsets.US_ASCII);
            } catch (IOException | RuntimeException e) {
                continue; // 리눅스가 아니거나 IPv6이 꺼져 있다
            }
            for (int i = 1; i < lines.size(); i++) {
                String[] f = lines.get(i).trim().split("\\s+");
                if (f.length < 13 || !f[1].endsWith(want)) {
                    continue;
                }
                try {
                    total += Long.parseLong(f[f.length - 1]);
                    found = true;
                } catch (NumberFormatException e) {
                    // 형식이 다른 줄이다. 그 줄만 건너뛴다.
                }
            }
        }
        return found ? total : -1;
    }
}
