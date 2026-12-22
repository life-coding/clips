package dev.clipsplatform.app.visibility.ops;

// 여러 번 주는 정수 인자(H37 device_type_code) 읽기. 틀린 값·개수 초과는 이름만 알리고 빈 집합이다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.app.visibility.search.ApiRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ParametersTest {

    private static ApiRequest get(List<String> values) {
        return ApiRequest.get("/api/v1/devices/status", Map.of("device_type_code", values));
    }

    @Test
    void readsRepeatedCodesWithoutDuplicates() {
        List<String> problems = new ArrayList<>();
        Set<Long> codes = Parameters.integers(get(List.of("1", "5", "1")), "device_type_code", 1, 4_294_967_295L, 16,
                problems);
        assertEquals(Set.of(1L, 5L), codes);
        assertTrue(problems.isEmpty());
    }

    @Test
    void missingIsEmpty() {
        List<String> problems = new ArrayList<>();
        Set<Long> codes = Parameters.integers(ApiRequest.get("/x", Map.of()), "device_type_code", 1, 10, 16, problems);
        assertTrue(codes.isEmpty());
        assertTrue(problems.isEmpty());
    }

    @Test
    void rejectsOutOfRangeNonNumberAndTooMany() {
        for (List<String> values : List.of(List.of("0"), List.of("1", "abc"), List.of("4294967296"),
                Collections.nCopies(17, "1"))) {
            List<String> problems = new ArrayList<>();
            Set<Long> codes = Parameters.integers(get(values), "device_type_code", 1, 4_294_967_295L, 16, problems);
            assertTrue(codes.isEmpty(), values::toString);
            assertEquals(List.of("device_type_code"), problems, values::toString);
        }
    }
}
