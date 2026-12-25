package dev.clipsplatform.data.schema.suggest;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 칸 이름 정규화. {@code sourceIpAddress}, {@code source_ip_address}, {@code src-ip}가 모두 {@code src_ip}가 되게 한다.
 *
 * <p>순서: camelCase 경계와 영숫자 아닌 문자에서 나눈다 → 소문자 → 토큰 동의어 → 구(句) 바꾸기. 동의어·구 표는
 * 규칙 파일({@link SuggestRules})에 있다. 정규식을 쓰지 않는다 — 입력이 적대적이라 역추적 폭발을 피한다.
 */
public final class NameTokens {

    private final SuggestRules rules;

    NameTokens(SuggestRules rules) {
        this.rules = rules;
    }

    /** 정규화 이름. 토큰이 없으면(한글만 있는 이름 등) 빈 문자열. */
    public String canonical(String raw) {
        List<String> tokens = new ArrayList<>();
        for (String token : split(raw)) {
            tokens.add(rules.tokenSynonyms.getOrDefault(token, token));
        }
        for (int i = 0; i < rules.phraseFrom.size(); i++) {
            tokens = replace(tokens, rules.phraseFrom.get(i), rules.phraseTo.get(i));
        }
        return String.join("_", tokens);
    }

    /**
     * OCSF {@code unmapped.<이름>}에 쓸 이름: 소문자 토큰을 {@code _}로 이은 것(동의어는 쓰지 않는다 — 원래 이름을
     * 알아볼 수 있어야 한다). OCSF 경로 조각 규칙 {@code [a-z0-9_]+}을 지킨다. 토큰이 없으면 빈 문자열.
     */
    public static String snake(String raw) {
        return String.join("_", split(raw));
    }

    /** camelCase 경계와 영숫자 아닌 문자에서 나눈 소문자 토큰. ASCII 영숫자만 남긴다. */
    public static List<String> split(String raw) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char previous = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean lower = c >= 'a' && c <= 'z';
            boolean upper = c >= 'A' && c <= 'Z';
            boolean digit = c >= '0' && c <= '9';
            if (!(lower || upper || digit)) {
                flush(tokens, current);
            } else {
                boolean previousLowerOrDigit = previous >= 'a' && previous <= 'z' || previous >= '0' && previous <= '9';
                // srcIp → src, ip. 대문자 연속(TCP)은 한 토큰으로 둔다.
                if (upper && previousLowerOrDigit) {
                    flush(tokens, current);
                }
                current.append(upper ? (char) (c - 'A' + 'a') : c);
            }
            previous = c;
        }
        flush(tokens, current);
        return tokens;
    }

    public static String lower(String raw) {
        return raw.toLowerCase(Locale.ROOT);
    }

    private static void flush(List<String> tokens, StringBuilder current) {
        if (!current.isEmpty()) {
            tokens.add(current.toString());
            current.setLength(0);
        }
    }

    private static List<String> replace(List<String> tokens, List<String> from, List<String> to) {
        List<String> out = new ArrayList<>(tokens.size());
        int i = 0;
        while (i < tokens.size()) {
            if (i + from.size() <= tokens.size() && tokens.subList(i, i + from.size()).equals(from)) {
                out.addAll(to);
                i += from.size();
            } else {
                out.add(tokens.get(i));
                i++;
            }
        }
        return out;
    }
}
