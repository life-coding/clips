package dev.clipsplatform.app.visibility.ops;

// 수신 설정의 거절(장비 대장·수신 설정 모듈) → RFC 9457 응답. 종류와 문제 유형의 대응은 spec/openapi/common.yaml §1이다.

import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.app.visibility.search.ProblemItem;
import dev.clipsplatform.data.ingestconfig.ConfigRejection;
import dev.clipsplatform.device.registry.RegistryRejection;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/** 거절 응답 만들기. 상태가 없다. */
final class ConfigProblems {

    private ConfigProblems() {
    }

    static ApiResponse of(RegistryRejection rejection, String requestId) {
        String type = switch (rejection.kind()) {
            case INVALID -> OpsProblems.BAD_REQUEST;
            case NOT_FOUND -> OpsProblems.NOT_FOUND;
            case NAME_CONFLICT -> OpsProblems.DEVICE_NAME_CONFLICT;
            case KEY_CONFLICT -> OpsProblems.DEVICE_KEY_CONFLICT;
            case DELETED -> OpsProblems.DEVICE_DELETED;
            case TOO_MANY_KEYS -> OpsProblems.DEVICE_TOO_MANY_KEYS;
            case IDENT_MODE_INCOMPLETE -> OpsProblems.DEVICE_IDENT_INCOMPLETE;
            case UNKNOWN_REFERENCE -> OpsProblems.DEVICE_UNKNOWN_REFERENCE;
            case LIMIT_EXCEEDED -> OpsProblems.DEVICE_LIMIT_EXCEEDED;
            case SELECTION_CONFLICT -> OpsProblems.SELECTION_CONFLICT;
        };
        List<ProblemItem> items = new ArrayList<>();
        for (RegistryRejection.Item item : rejection.items()) {
            items.add(new ProblemItem(item.reason(), item.pointer(), item.field(), OptionalInt.empty(),
                    OptionalInt.empty(), Optional.empty()));
        }
        return OpsProblems.problem(type, rejection.getMessage(), requestId, items);
    }

    static ApiResponse of(ConfigRejection rejection, String requestId) {
        String type = switch (rejection.kind()) {
            case INVALID -> OpsProblems.BAD_REQUEST;
            case NOT_FOUND -> OpsProblems.NOT_FOUND;
            case LISTENER_PORT_IN_USE -> OpsProblems.LISTENER_PORT_IN_USE;
            case LISTENER_REJECTED -> OpsProblems.LISTENER_REJECTED;
            case DEVICE_TYPE_NAME_CONFLICT -> OpsProblems.DEVICE_TYPE_NAME_CONFLICT;
            case DEVICE_TYPE_BUILTIN -> OpsProblems.DEVICE_TYPE_BUILTIN;
            case DEVICE_TYPE_RETIRED -> OpsProblems.DEVICE_TYPE_RETIRED;
            case DEVICE_TYPE_IN_USE -> OpsProblems.DEVICE_TYPE_IN_USE;
            case DEVICE_TYPE_REJECTED -> OpsProblems.DEVICE_TYPE_REJECTED;
            case CONFLICT -> OpsProblems.CONFLICT;
            case MAPPING_INVALID -> OpsProblems.MAPPING_INVALID;
            case UNKNOWN_REFERENCE -> OpsProblems.DEVICE_UNKNOWN_REFERENCE;
            case LIMIT_EXCEEDED -> OpsProblems.DEVICE_LIMIT_EXCEEDED;
            case SELECTION_CONFLICT -> OpsProblems.SELECTION_CONFLICT;
        };
        List<ProblemItem> items = new ArrayList<>();
        for (ConfigRejection.Item item : rejection.items()) {
            items.add(new ProblemItem(item.reason(), item.pointer(), Optional.empty(), OptionalInt.empty(),
                    OptionalInt.empty(), Optional.empty()));
        }
        return OpsProblems.problem(type, rejection.getMessage(), requestId, items);
    }

    /** PostgreSQL을 쓸 수 없다(spec: 503). 있는 것을 없다고(404) 말하지 않는다. */
    static ApiResponse storageUnavailable(String requestId) {
        return OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE, "설정 저장소(PostgreSQL)를 쓸 수 없다", requestId);
    }

    /** 이 server 구성에 PostgreSQL이 없다. */
    static ApiResponse notConfigured(String requestId) {
        return OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE,
                "이 server에는 설정 저장소(PostgreSQL)가 구성되지 않았다", requestId);
    }
}
