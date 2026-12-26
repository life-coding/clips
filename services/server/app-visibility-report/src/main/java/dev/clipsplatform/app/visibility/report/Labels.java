package dev.clipsplatform.app.visibility.report;

// 값 → 사람이 읽는 글자 (화면 shape.ts makeLabeler·design-system formatValue의 보고서 몫).
// 코드값은 필드의 표시 사전(field registry label_dictionary → display dictionary)으로 이름을 푼다 — 화면과 같은 이름이 나오게.
// 수는 보고서답게 **줄이지 않고** 천 단위로 적는다(화면 칸은 10만 이상을 1.2M처럼 줄인다 — 숫자는 같고 적는 법만 다르다).

import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.catalog.DisplayDictionary;
import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Locale;
import java.util.Optional;

/** 이름 풀기와 값 서식. 만든 뒤 불변이고 스레드 안전하다(DecimalFormat은 호출마다 새로 만든다). */
final class Labels {

    /** 값이 없는 묶음의 이름(화면 NO_VALUE와 같다 — "–"는 0이나 모름처럼 읽힌다). */
    static final String NO_VALUE = "값 없음";
    /** 숫자가 없을 때(0이 아니다). */
    static final String NO_NUMBER = "–";

    private final FieldRegistry fields;
    private final DisplayDictionaries dictionaries;
    private final ZoneId zone;

    Labels(FieldRegistry fields, DisplayDictionaries dictionaries, ZoneId zone) {
        this.fields = fields;
        this.dictionaries = dictionaries;
        this.zone = zone;
    }

    ZoneId zone() {
        return zone;
    }

    /** 다른 시간대로(이력 줄은 만든 때의 시간대를 쓴다 — 설치 시간대가 바뀌어도 다시 만들기가 같은 기간을 본다). */
    Labels withZone(ZoneId other) {
        return other.equals(zone) ? this : new Labels(fields, dictionaries, other);
    }

    /** 칸 값의 이름: 사전에 있으면 {@code display_name}(없으면 {@code label}), 없으면 값 글자. null이면 {@link #NO_VALUE}. */
    String label(String column, Object value) {
        if (value == null) {
            return NO_VALUE;
        }
        Optional<DisplayDictionary> dictionary = fields.find(column).flatMap(FieldDefinition::labelDictionary)
                .flatMap(dictionaries::find);
        if (dictionary.isPresent()) {
            Optional<JsonObject> entry = entry(dictionary.get(), value);
            if (entry.isPresent()) {
                Optional<String> name = Js.text(entry.get(), "display_name").or(() -> Js.text(entry.get(), "label"));
                if (name.isPresent()) {
                    return name.get();
                }
            }
        }
        return value instanceof String text ? text : Js.scalar(value).toJson();
    }

    private static Optional<JsonObject> entry(DisplayDictionary dictionary, Object value) {
        if (value instanceof Number number && DisplayDictionary.KEY_INT64.equals(dictionary.keyType())) {
            return dictionary.entry(number.longValue());
        }
        String wanted = value instanceof String text ? text : Js.scalar(value).toJson();
        for (Json item : dictionary.entries().items()) {
            if (item instanceof JsonObject entry) {
                Optional<Json> code = entry.find("code");
                boolean same = code.isPresent() && (code.get() instanceof JsonString text ? text.value().equals(wanted)
                        : code.get() instanceof JsonNumber n && n.integral() && String.valueOf(n.longValue()).equals(wanted));
                if (same) {
                    return Optional.of(entry);
                }
            }
        }
        return Optional.empty();
    }

    /** 단위에 맞는 수 글자(spec/content common.schema.json Unit). 값이 없으면 {@link #NO_NUMBER}. */
    String number(Optional<Double> value, String unit) {
        if (value.isEmpty() || !Double.isFinite(value.get())) {
            return NO_NUMBER;
        }
        double v = value.get();
        return switch (unit) {
            case "eps" -> plain(v) + "/s";
            case "bytes" -> bytes(v);
            case "bps" -> plain(v) + " bps";
            case "pps" -> plain(v) + " pps";
            case "percent" -> plain(v) + "%";
            case "ms" -> plain(v) + " ms";
            case "seconds" -> seconds(v);
            case "timestamp" -> time(Instant.ofEpochMilli((long) v));
            default -> plain(v);
        };
    }

    /**
     * 걸린 시간(초) 글자: 1분 안은 초, 1시간 안은 분, 하루 안은 시간(소수 한 자리), 그 위는 일. 화면 formatSeconds(design-system
     * viz/shared.tsx)와 같은 규칙이다 — 평균 처리 시간이 "5400 s"로 보이지 않게(FX12).
     */
    static String seconds(double value) {
        double abs = Math.abs(value);
        String sign = value < 0 ? "-" : "";
        if (abs < 60) {
            return sign + Math.round(abs) + "초";
        }
        if (abs < 3600) {
            return sign + Math.round(abs / 60) + "분";
        }
        if (abs < 86_400) {
            return sign + plain(Math.round(abs / 360) / 10.0) + "시간";
        }
        return sign + plain(Math.round(abs / 8640) / 10.0) + "일";
    }

    /** 시각 글자(시스템 시간대, 분까지). */
    String time(Instant at) {
        return ReportPeriods.minute(at, zone);
    }

    /** 결과의 시각 값(RFC 3339 글자) → 시각. 아니면 빈 값. */
    static Optional<Instant> instant(Object value) {
        if (value instanceof String text) {
            try {
                return Optional.of(Instant.parse(text));
            } catch (java.time.format.DateTimeParseException e) {
                // 시각 칸에 시각이 아닌 값이 왔다 — 글자 그대로 적는다(호출자가 빈 값을 보고 글자로 쓴다).
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    /** 천 단위 쉼표, 정수가 아니면 소수 둘째 자리까지. */
    static String plain(double value) {
        DecimalFormat format = new DecimalFormat(value == Math.rint(value) ? "#,##0" : "#,##0.##",
                DecimalFormatSymbols.getInstance(Locale.ROOT));
        return format.format(value);
    }

    private static String bytes(double value) {
        String[] units = {"B", "KiB", "MiB", "GiB", "TiB"};
        double v = value;
        int at = 0;
        while (Math.abs(v) >= 1024 && at < units.length - 1) {
            v /= 1024;
            at++;
        }
        return plain(Math.round(v * 10) / 10.0) + " " + units[at];
    }

    /** 비교 한 줄: "지난 기간 1,000 · +20.0%". 비교 값이 없으면 "비교 불가". 지난 값이 0이면 비율 없이. */
    String comparison(Optional<Double> value, Optional<Double> previous, String unit) {
        if (previous.isEmpty()) {
            return "지난 기간 비교 불가";
        }
        String base = "지난 기간 " + number(previous, unit);
        if (value.isEmpty() || previous.get() == 0) {
            return base;
        }
        double change = (value.get() - previous.get()) / Math.abs(previous.get()) * 100;
        return base + " · " + (change > 0 ? "+" : "") + String.format(Locale.ROOT, "%.1f", change) + "%";
    }
}
