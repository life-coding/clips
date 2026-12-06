package dev.clipsplatform.data.ingest.parse.scan;

import static org.junit.jupiter.api.Assertions.fail;

import dev.clipsplatform.data.schema.Parsers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 형식 골든 말뭉치(schema/golden/formats) 읽기와 결과 표기. Go {@code internal/parse/scan/golden_test.go}와 같은 규칙이다 —
 * 표기가 한 글자라도 다르면 대조가 깨지므로 두 쪽을 함께 고친다.
 */
final class FormatCorpus {

    private FormatCorpus() {
    }

    /** 형식 정의 하나와 정적 이름(봉투 + 헤더). */
    record GoldenSpec(Spec spec, List<String> names) {
    }

    record Case(String spec, byte[] line) {
    }

    static Path dir() {
        String root = System.getProperty("clips.repoRoot");
        if (root == null) {
            fail("clips.repoRoot 시스템 속성이 없다. Gradle로 돌린다");
        }
        return Path.of(root, "schema", "golden", "formats");
    }

    /** \xHH만 푼다(input.txt·specs.txt 규칙). */
    static byte[] unescape(String s) {
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[in.length];
        int n = 0;
        for (int i = 0; i < in.length; i++) {
            if (in[i] == '\\' && i + 4 <= in.length && in[i + 1] == 'x') {
                int hi = Character.digit(in[i + 2], 16);
                int lo = Character.digit(in[i + 3], 16);
                if (hi >= 0 && lo >= 0) {
                    out[n++] = (byte) (hi << 4 | lo);
                    i += 3;
                    continue;
                }
            }
            out[n++] = in[i];
        }
        return java.util.Arrays.copyOf(out, n);
    }

    static Map<String, GoldenSpec> specs() {
        List<String> lines = read("specs.txt");
        Map<String, GoldenSpec> specs = new HashMap<>();
        String name = null;
        Map<String, String> cur = null;
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("[")) {
                if (cur != null) {
                    specs.put(name, build(name, cur));
                }
                name = line.substring(1, line.length() - 1);
                cur = new HashMap<>();
                continue;
            }
            int eq = line.indexOf('=');
            if (eq < 0 || cur == null) {
                fail("specs.txt: 줄 모양이 아니다: " + line);
            }
            cur.put(line.substring(0, eq).strip(),
                    new String(unescape(line.substring(eq + 1).strip()), StandardCharsets.ISO_8859_1));
        }
        if (cur != null) {
            specs.put(name, build(name, cur));
        }
        return specs;
    }

    private static int num(Map<String, String> kv, String key, int def) {
        String v = kv.get(key);
        return v == null ? def : Integer.parseInt(v);
    }

    private static byte one(Map<String, String> kv, String key, int def) {
        String v = kv.get(key);
        if (v == null) {
            return (byte) def;
        }
        if (v.length() != 1) {
            fail(key + "는 1바이트");
        }
        return (byte) v.charAt(0);
    }

    private static GoldenSpec build(String name, Map<String, String> kv) {
        int framing = switch (kv.getOrDefault("framing", "none")) {
            case "none" -> Spec.FRAMING_NONE;
            case "syslog_rfc5424" -> Spec.FRAMING_SYSLOG_RFC5424;
            case "syslog_rfc3164" -> Spec.FRAMING_SYSLOG_RFC3164;
            case "syslog" -> Spec.FRAMING_SYSLOG;
            default -> throw new IllegalStateException(name + ": framing");
        };
        int body = switch (kv.get("body")) {
            case "delimited" -> Spec.BODY_DELIMITED;
            case "leef" -> Spec.BODY_LEEF;
            case "cef" -> Spec.BODY_CEF;
            case "kv" -> Spec.BODY_KV;
            case "json" -> Spec.BODY_JSON;
            default -> throw new IllegalStateException(name + ": body");
        };
        List<String> names = new ArrayList<>(Parsers.ENVELOPE_FIELDS);
        byte delimiter = 0;
        byte quote = 0;
        int headerCount = 0;
        byte headerSep = 0;
        int pairSepHeader = -1;
        byte pairSep = 0;
        byte kvSep = 0;
        byte[] quotes = new byte[0];
        boolean backslash = false;
        switch (body) {
            case Spec.BODY_DELIMITED -> {
                delimiter = one(kv, "delimiter", ',');
                quote = one(kv, "quote", 0);
            }
            case Spec.BODY_LEEF, Spec.BODY_CEF -> {
                List<String> cols = List.of(kv.get("header_columns").split(","));
                names.addAll(cols);
                headerCount = cols.size();
                headerSep = one(kv, "header_delimiter", '|');
                String src = kv.get("pair_delimiter_source");
                if (src != null) {
                    pairSepHeader = cols.indexOf(src.substring("header:".length()));
                }
                pairSep = one(kv, "pair_delimiter", '\t');
                kvSep = one(kv, "kv_separator", '=');
            }
            case Spec.BODY_KV -> {
                pairSep = one(kv, "pair_delimiter", ' ');
                kvSep = one(kv, "kv_separator", '=');
                String q = kv.getOrDefault("kv_quote", "\"'");
                quotes = q.equals("none") ? new byte[0] : q.getBytes(StandardCharsets.ISO_8859_1);
                backslash = !"none".equals(kv.get("escape"));
            }
            default -> {
                // json: arrays·max_depth만 쓴다.
            }
        }
        Spec spec = new Spec(framing, "true".equals(kv.get("framing_required")), body, num(kv, "min_fields", 0),
                num(kv, "max_line_bytes", 65536), num(kv, "max_fields", 512), num(kv, "max_field_bytes", 8192),
                delimiter, quote, headerCount, headerSep, pairSepHeader, pairSep, kvSep, quotes, backslash,
                "skip".equals(kv.get("arrays")), num(kv, "max_depth", 8));
        return new GoldenSpec(spec, List.copyOf(names));
    }

    static List<Case> cases() {
        List<Case> cases = new ArrayList<>();
        for (String raw : read("input.txt")) {
            if (raw.isEmpty() || raw.startsWith("#")) {
                continue;
            }
            int sp = raw.indexOf(' ');
            String name = sp < 0 ? raw : raw.substring(0, sp);
            String line = sp < 0 ? "" : raw.substring(sp + 1);
            cases.add(new Case(name, unescape(line)));
        }
        return cases;
    }

    static List<String> read(String file) {
        try {
            String text = Files.readString(dir().resolve(file), StandardCharsets.UTF_8).replace("\r\n", "\n");
            // Go strings.Split처럼 끝 빈 줄도 하나의 항목이지만 빈 줄은 건너뛰므로 결과는 같다.
            return List.of(text.split("\n", -1));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 0x20~0x7E는 그대로, 그 밖과 '\'는 \xHH(대문자). Go quoteBytes와 같다. */
    static String quote(byte[] b, int off, int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = off; i < off + len; i++) {
            int c = b[i] & 0xff;
            if (c < 0x20 || c > 0x7E || c == '\\') {
                sb.append("\\x").append(String.format("%02X", c));
            } else {
                sb.append((char) c);
            }
        }
        return sb.toString();
    }

    private static String span(Scanner s, int start, int end) {
        if (start < 0) {
            return "<absent>";
        }
        return quote(s.array(), s.base() + start, end - start);
    }

    /** 한 사례의 결과. Go render와 같다. */
    static String render(Scanner s, GoldenSpec gs, boolean ok) {
        StringBuilder sb = new StringBuilder();
        if (!ok) {
            sb.append("reject\t").append(Parsers.RejectReason.values()[s.reason()].name().toLowerCase(java.util.Locale.ROOT))
                    .append('\n');
            return sb.toString();
        }
        sb.append("ok\tbody=").append(s.bodyStart()).append("\tsanitized=").append(s.sanitized())
                .append("\tmalformed=").append(s.malformed()).append('\n');
        for (int i = 0; i < s.posCount(); i++) {
            sb.append("pos\t").append(i).append('\t').append(span(s, s.posStart(i), s.posEnd(i))).append('\n');
        }
        for (int i = 0; i < s.namedCount(); i++) {
            if (s.namedStatic(i) >= 0) {
                sb.append("static\t").append(gs.names().get(s.namedStatic(i)));
            } else {
                sb.append("key\t").append(span(s, s.keyStart(i), s.keyEnd(i)));
            }
            sb.append('\t').append(span(s, s.valStart(i), s.valEnd(i))).append('\n');
        }
        return sb.toString();
    }
}
