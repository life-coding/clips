/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/openapi/alerting.yaml
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */
export interface paths {
    "/api/v1/alert-rules": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 룰 목록 — 기본 룰(덮어쓰기 적용) + 사용자 룰 */
        get: operations["listAlertRules"];
        put?: never;
        /**
         * 사용자 룰 만들기 (검색 조건에서 바로 — AL-R11)
         * @description server가 조건을 보고 `kind`(`realtime`·`periodic`)를 정한다(AL-D22, §4.1): **필터 IR + 건수 임계 + 창 ≤ 15분 + 묶음 키 ≤ 2개 +
         *     §4.3.2 IR 범위(정규식 없음 — AL-D21, 와일드카드는 앞 고정 + `*` 하나)**이면 `realtime`, 아니면 `periodic`. 실시간이 안 되는 이유는
         *     응답 `kind_reasons`에 있다 — 화면이 한 줄로 보인다.
         *
         *     | 거절 | 응답 |
         *     |---|---|
         *     | IR이 스키마에 맞지 않다, 모르는 필드 | `400`(data-query.yaml과 같은 `data.query.*` 문제 유형) |
         *     | 없는 채널, `aggregation`인데 `condition` 없음, 필드가 그 장비 유형 범위 밖 | `422 data.alerting.rule-rejected`, `errors[].pointer` |
         *
         */
        post: operations["createAlertRule"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/alert-rules/{ruleId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                ruleId: components["parameters"]["RuleId"];
            };
            cookie?: never;
        };
        /** 룰 하나 */
        get: operations["getAlertRule"];
        /**
         * 사용자 룰 고치기 (전체 바꾸기)
         * @description **사용자 룰만.** 기본 룰은 `409 data.alerting.builtin-rule` — 기본 룰은 고치지 않고 `PUT .../override`로 덮어쓴다(§4.4.2).
         *     뜻이 바뀌면 `rule_version`이 1 오르고 `kind`를 다시 정한다. 열린 알람은 발동 당시 판(`rule_version`)을 그대로 가진다.
         *
         */
        put: operations["updateAlertRule"];
        post?: never;
        /**
         * 사용자 룰 지우기
         * @description **기본 룰은 지울 수 없다**(`409 data.alerting.builtin-rule`) — 끄기만 한다(§4.9). 지운 룰의 열린 알람은 남고 사람이 닫는다(새 발동은 없다).
         *
         */
        delete: operations["deleteAlertRule"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/alert-rules/{ruleId}/override": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                ruleId: components["parameters"]["RuleId"];
            };
            cookie?: never;
        };
        get?: never;
        /**
         * 기본 룰 덮어쓰기 (켜기·끄기, 임계, 채널, 억제 창)
         * @description **기본 룰만**(사용자 룰은 `409 data.alerting.builtin-rule`이 아니라 `409 data.alerting.user-rule` — 사용자 룰은 `PUT /api/v1/alert-rules/{ruleId}`로 고친다).
         *     덮어쓰기는 기본 룰과 **따로** 저장한다(`alert_rule_override`, §4.4.2) — 업그레이드로 기본 룰이 바뀌어도 사용자 값이 남는다.
         *     생략한 칸은 기본 룰 값을 쓴다. 전체 바꾸기다(보낸 것이 새 덮어쓰기다).
         *
         */
        put: operations["putAlertRuleOverride"];
        post?: never;
        /** 기본 룰 덮어쓰기 지우기 (기본값으로 되돌리기) */
        delete: operations["deleteAlertRuleOverride"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/alert-rules/preview": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * "지난 7일이었다면 몇 번" 미리보기 작업 시작 (AL-R12)
         * @description 룰 초안을 IR 집계 질의로 바꿔 지난 7일을 센다(§4.7): `filter` + `group_by` + 시간 버킷(= 창 길이) 건수 → `count_gte` 이상인 버킷 → 억제 창 적용 →
         *     "알림 횟수". 결과는 작업(`Job.result` = `AlertRulePreviewResult`)이다. 시간 상한 60초, 넘으면 24시간 × 7 환산(AL-D26).
         *
         *     `health` 룰은 미리보기가 없다(`422 data.alerting.rule-rejected`). `aggregation` 룰은 버킷마다 `condition`을 본다.
         *
         */
        post: operations["previewAlertRule"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/alerts": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 알람 목록
         * @description 기본 정렬은 **심각도 내림차순 → 마지막 발생 내림차순**(AL-R6). 기간(`from`·`to`)은 `last_at`에 건다.
         *     경보 큐(SC2 WF2)와 같은 화면이 쓴다(AL-D10). 테넌트·사이트는 사용자의 권한 범위로 server가 거른다(ADR-0003 §5).
         *
         */
        get: operations["listAlerts"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/alerts/{alertId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        /**
         * 알람 상세 — 활동(전이·메모), 통지 기록, 근거 구간
         * @description `evidence`가 관련 로그 검색으로 가는 길이다(AL-R13): `time_range` + `filter`를 그대로 `POST /api/v1/logs/search`에 넣으면 된다.
         *     `caution`은 이 요청 때 server가 근거 범위로 세어 채운다(`AlertCaution` — 상한·시간 제한, 실패하면 `null`이고 상세는 그대로 준다).
         *
         */
        get: operations["getAlert"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/alerts/{alertId}/ack": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 확인 (new → acknowledged) */
        post: operations["ackAlert"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/alerts/{alertId}/assign": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 담당 지정·변경 (→ assigned) */
        post: operations["assignAlert"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/alerts/{alertId}/memos": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 메모 덧붙이기 (고치지 않고 덧붙인다) */
        post: operations["addAlertMemo"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/alerts/{alertId}/reopen": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /** 다시 열기 (resolved → new) */
        post: operations["reopenAlert"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/alerts/{alertId}/resolve": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 해결 (→ resolved, 사유 필수)
         * @description 사유 `false_positive`(오탐)는 룰 품질 통계에 쓴다(§4.5).
         */
        post: operations["resolveAlert"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/alerts/summary": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 기간 알람 요약 — 발생·해결·기간 끝 미처리 건수, 평균 처리 시간 (FX12)
         * @description 보안 요약 보고서의 "기간 알람 요약"(docs/spec/report.md RP-G1, 콘텐츠 원천 `alert_summary` — spec/content/README.md §4.36).
         *     목록(`listAlerts`)이 "지금 열린 알람"을 보여 준다면, 이것은 **고른 기간 `[from, to)`에 무슨 일이 있었나**를 센다.
         *     화면(Report)과 server 보고서(PDF·Excel)가 같은 경로를 불러 같은 숫자를 낸다(RP-R12).
         *
         *     | 칸 | 뜻 (알람 행의 지금 값으로 센다) |
         *     |---|---|
         *     | `raised` | 기간에 **새로 생긴** 알람 — `first_at ∈ [from, to)`. 해결 뒤 억제 창 안에서 다시 울려 같은 알람이 다시 열린 것(`reopen_count`)은 새로 세지 않는다 |
         *     | `resolved` | 기간에 **해결된** 알람 — `resolved_at ∈ [from, to)`(사람 해결·자동 해소 모두). 그 뒤 다시 열려 지금 열린 알람은 들지 않는다 |
         *     | `open_at_end` | **기간 끝에 남은** 알람 — `first_at < to`이고 지금 열려 있거나 `to` 뒤에 해결됐다. 기간 끝 전에 해결됐다가 `to` 뒤에 다시 열린 알람도 여기 든다(해결 이력을 행 하나로 다 담지 않아 근사다 — 지난 기간 보고서에서만 생긴다) |
         *     | `mean_resolve_seconds` | `resolved`에 든 알람의 평균(`resolved_at − first_at`, 초). 해결된 알람이 없으면 `null`(0이 아니다) |
         *
         *     테넌트는 사용자의 권한 범위로 server가 거른다(목록과 같다). 유지보수 창 안 알람도 센다(목록과 같다).
         *
         */
        get: operations["summarizeAlerts"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/maintenance-windows": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * 유지보수 창 목록 (시작 순)
         * @description 기본은 **끝나지 않은** 창(`ends_at > 지금`)만 준다. 지난 창도 보려면 `include_ended=true`(시작 늦은 순).
         */
        get: operations["listMaintenanceWindows"];
        put?: never;
        /**
         * 유지보수 창 만들기 (단발 — 반복은 MVP 밖, AL-D27)
         * @description | 거절 | 응답 |
         *     |---|---|
         *     | `ends_at` ≤ `starts_at`, `scope_type`·`scope_id` 짝이 안 맞음, 모르는 대상 종류 | `422 data.alerting.maintenance-rejected` |
         *
         */
        post: operations["createMaintenanceWindow"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/maintenance-windows/{windowId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                windowId: components["parameters"]["MaintenanceWindowId"];
            };
            cookie?: never;
        };
        /** 유지보수 창 하나 */
        get: operations["getMaintenanceWindow"];
        /**
         * 유지보수 창 고치기 (전체 바꾸기)
         * @description 끝난 창도 고칠 수 있지만 지난 알람의 `in_maintenance`는 바뀌지 않는다(info.description "유지보수 창"). 거절은 만들기와 같다.
         */
        put: operations["updateMaintenanceWindow"];
        post?: never;
        /** 유지보수 창 지우기 (진행 중이면 지금 끝난다) */
        delete: operations["deleteMaintenanceWindow"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/notification-channels": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /** 통지 채널 목록 (비밀 값 없이) */
        get: operations["listNotificationChannels"];
        put?: never;
        /**
         * 채널 만들기 (메일·Webhook)
         * @description | 거절 | 응답 |
         *     |---|---|
         *     | Webhook URL이 링크 로컬·루프백·미지정 주소, `http`인데 `allow_http` 아님, 메일 주소 모양이 틀림 | `422 data.alerting.channel-rejected` |
         *     | `smtp_host`가 링크 로컬·미지정 주소 | `422 data.alerting.channel-rejected` |
         *     | `channel_type`이 `console`이거나 모르는 값 | `422 data.alerting.channel-rejected` |
         *     | 같은 이름의 채널이 있다 | `409 common.conflict` |
         *
         */
        post: operations["createNotificationChannel"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/notification-channels/{channelId}": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                channelId: components["parameters"]["ChannelId"];
            };
            cookie?: never;
        };
        /** 채널 하나 (비밀 값 없이) */
        get: operations["getNotificationChannel"];
        /**
         * 채널 고치기 (전체 바꾸기, 비밀 값은 생략하면 그대로)
         * @description 쓰기 전용 비밀 값(`email.password`, `webhook.signing_secret`, `webhook.headers`의 값)은 **생략하면 지금 값을 그대로 둔다** — 화면이 비밀 값을
         *     다시 받지 않아도 다른 칸을 고칠 수 있게. 지우려면 `email.password`에 빈 문자열을 보낸다. `channel_type`은 바꿀 수 없다(`422`).
         *
         *     **보내는 곳이 바뀌면 비밀 값을 이어 쓰지 않는다.** Webhook URL의 출처(scheme·host·port)가 바뀌었는데 저장된 추가 헤더가 있고 `headers`를 생략했거나,
         *     `smtp_host`가 바뀌었는데 저장된 비밀번호가 있고 `password`를 생략했으면 `422 data.alerting.channel-rejected`(위치 `/webhook/headers`·
         *     `/email/password`)다 — 비밀 값을 새 대상에 다시 넣거나(헤더는 `{}`로 지울 수 있다) 지운다. 서명 키는 대상에 보내지 않으므로(서명만 보낸다) 이어 쓴다.
         *
         */
        put: operations["updateNotificationChannel"];
        post?: never;
        /**
         * 채널 지우기
         * @description 룰(사용자 룰·기본 룰 덮어쓰기)이 이 채널을 쓰고 있으면 `409 data.alerting.channel-in-use`이고 `errors[]`에 쓰는 룰을 담는다 —
         *     조용히 룰에서 빼면 사람이 모르는 사이 통지가 끊긴다.
         *
         */
        delete: operations["deleteNotificationChannel"];
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/api/v1/notification-channels/{channelId}/test": {
        parameters: {
            query?: never;
            header?: never;
            path: {
                channelId: components["parameters"]["ChannelId"];
            };
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * 시험 발송 (저장한 채널로 지금 한 번)
         * @description `event: channel.test`인 `AlertNotification`(Webhook) 또는 시험 메일을 **재시도 없이** 한 번 보내고 결과를 돌려준다. 시간 상한 3초(§4.6)라
         *     응답은 그 안에 온다. 받는 쪽 응답 본문은 돌려주지 않는다(내부 포트 탐색에 쓰이지 않게 — 분류·상태 코드·시간만).
         *     채널당 5초에 한 번(`429 common.rate-limited`). **보내기 전에** 감사 이벤트를 남긴다 — 대상(Webhook URL의 출처, 메일 릴레이 `host:port`와 받는 사람 수)을
         *     담는다. 감사를 남기지 못하면 보내지 않고 `503`이다(시간 초과·연결 끊김으로 끝난 시험도 기록에 남게).
         *
         */
        post: operations["testNotificationChannel"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/alerting/firings": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * realtime이 발동 묶음을 server에 넘긴다 (server가 연다)
         * @description 규약은 realtime-alerting.md §3. 알림은 Journal `event` 스트림을 거치지 않고 **이 경로로 바로** 온다(alerting.md §4.1).
         *     server는 묶기·억제·유지보수 창을 보고 알람을 저장한 뒤 **커밋하고 나서** 응답한다(통지는 응답과 따로 비동기).
         *
         *     - **멱등:** `firing_id`가 같은 발동은 한 번만 센다. server는 최근 10분의 `firing_id`를 기억한다. realtime은 응답을 못 받으면 같은 묶음을 다시 보낸다.
         *     - 묶음 하나에 1,000개, 본문 1 MiB까지(`413`). 발동(`fire`)은 모으지 않고 바로 보낸다 — 5초 예산의 5번 단계(300ms)다.
         *
         */
        post: operations["postRealtimeFirings"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/alerting/rules/snapshot": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * realtime이 실시간 룰 스냅샷을 가져간다 (long-poll, server가 연다)
         * @description 규약은 [spec/interfaces/realtime-alerting.md](../interfaces/realtime-alerting.md) §2. ingest-config.yaml `GET /internal/config/snapshot`과
         *     **같은 모양**이다(IC-D6): server 안에서는 PostgreSQL `LISTEN/NOTIFY`로 룰 변경을 알고(alerting.md §4.9 #5), realtime에는 long-poll로 준다.
         *
         *     | 경우 | 응답 |
         *     |---|---|
         *     | `since` 생략(기동) | 최신 `200` |
         *     | 리비전 > `since` | 바로 최신 `200`(늘 전체) |
         *     | 리비전 ≤ `since`, `wait` > 0 | 바뀌면 `200`, `wait`초 안에 없으면 `304` |
         *     | `since` > 리비전(DB 복원) | 최신 `200` + `X-Rule-Revision-Reset: true` |
         *     | PostgreSQL을 읽을 수 없다 | `503` — realtime은 지금 룰로 계속 돈다 |
         *
         */
        get: operations["getRealtimeRuleSnapshot"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
    "/internal/alerting/state": {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        /**
         * server가 realtime의 룰 상태를 읽는다 (realtime이 연다)
         * @description 적용한 룰 리비전, 룰별 키 수·키 상한 초과(AL-N8)·마지막 발동. server는 `/internal/metrics`와 같이 1초마다 읽어 룰 목록의 `status`를 채운다.
         *     소비자 지연(`realtime.lag` 판정의 입력)은 여기가 아니라 realtime의 `GET /internal/metrics` `consumers[]`다(ops-metrics.yaml).
         *
         */
        get: operations["getRealtimeRuleState"];
        put?: never;
        post?: never;
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
}
export interface webhooks {
    alertNotification: {
        parameters: {
            query?: never;
            header?: never;
            path?: never;
            cookie?: never;
        };
        get?: never;
        put?: never;
        /**
         * Webhook 채널로 보내는 본문 (server → 받는 쪽)
         * @description info.description "Webhook 발신"의 서명·안전 규칙을 따른다. 받는 쪽은 `2xx`로 답한다 — `2xx`를 받은 시각이 5초 측정의 끝이다(AL-D25).
         *     3초 안에 답이 없거나 `2xx`가 아니면(3xx 포함) 실패로 보고 재시도한다.
         *
         */
        post: operations["alertNotificationWebhook"];
        delete?: never;
        options?: never;
        head?: never;
        patch?: never;
        trace?: never;
    };
}
export interface components {
    schemas: {
        /** 행위자 */
        Actor: {
            display_name?: string | null;
            /** @description 사용자 ID. `system`이면 `null`. */
            id?: string | null;
            /**
             * @description `user` 사람 / `system` 엔진(자동 해결·조건 해소·건수 갱신)
             * @enum {string}
             */
            kind: "user" | "system";
        };
        /**
         * 알람
         * @description alerting.md §4.8 `alert` 행. 알람 하나 = 룰 하나 × 대상 하나 × 묶음 키 값 하나.
         */
        Alert: components["schemas"]["AlertFields"];
        /**
         * 활동 한 건
         * @description alerting.md §4.8 `alert_activity`. 고치지 않고 덧붙인다. `kind`: `state` 처리 상태 전이 / `assign` 담당 변경 / `memo` 메모 /
         *     `count` 건수 갱신(요약 — 갱신마다가 아니라 server가 분 단위로 묶어 남긴다) / `condition` 조건 상태 변경 / `severity` 심각도 오름.
         *     `condition`·`severity`는 S24에서 더했다 — 조건 해소(AL-D7·D24)와 재통지(AL-D23)가 왜 일어났는지 화면에 남겨야 해서다.
         *
         */
        AlertActivity: {
            actor: components["schemas"]["Actor"];
            at: components["schemas"]["Timestamp"];
            /** @description 이전 값(상태 이름, 담당자 ID, 건수, 심각도). 없으면 `null`. */
            from?: string | null;
            id: string;
            /** @enum {string} */
            kind: "state" | "assign" | "memo" | "count" | "condition" | "severity";
            memo?: string | null;
            to?: string | null;
        };
        AlertAssignRequest: {
            /** @description 담당자 사용자 ID. `me`는 요청한 사용자. */
            assignee: string;
            memo?: string;
        };
        /**
         * 주의 문장 (CF-D13, S30)
         * @description 판단을 바꾸는 사실 한 줄(docs/ui/core-flow.md CF-D13 — 예: "차단 알람인데 허용 214건이 섞여 있다"). 무엇을 셀지는 룰 콘텐츠의
         *     `caution`(spec/content alert-rule.schema.json `Caution`)이 정하고 server는 세기만 한다(ADR-0009).
         *
         *     **계산** — 알람 상세(`GET /api/v1/alerts/{alertId}`)를 줄 때마다:
         *     1. 범위: `AlertEvidence`의 `time_range`(수신 시각)와 같은 기간, `AlertEvidence.filter`에서 룰 `filter`만 `caution.filter`로 바꾼 조건
         *        (대상·묶음 키 값 `eq`는 그대로). 룰 `filter`는 넣지 않는다 — 차단 룰 안에서 허용을 세면 늘 0이다.
         *     2. 기간이 **7일**보다 길면 끝에서 7일만 센다(긴 알람이 상세마다 큰 질의를 내지 않게). 실제로 센 기간이 `time_range`다.
         *     3. 질의 하나, 시간 상한 **2초**. 넘기거나 실패하면 `caution`은 `null`이고 상세의 나머지는 그대로 준다(주의 상자는 덧붙이는 정보다).
         *     4. 건수 ≥ `caution.count_gte`(기본 1)일 때만 `text`의 `{count}`를 천 단위 쉼표 정수로 채워 준다.
         *
         *     사용자 룰은 v0에 `caution`이 없다(`AlertRuleSpec`) — 기본 룰만 주의 문장이 있다.
         *
         */
        AlertCaution: {
            /**
             * Format: int64
             * @description 센 건수.
             */
            count: number;
            /** @description 센 조건(IR 필터 노드). `time_range`와 함께 `POST /api/v1/logs/search`에 넣으면 센 로그가 나온다. */
            filter: Record<string, unknown>;
            /** @description 채운 문장. 글자 그대로 보인다(HTML 아님). */
            text: string;
            /** @description 실제로 센 기간(수신 시각). 7일 상한에 걸리면 `AlertEvidence.time_range`보다 짧다. */
            time_range: components["schemas"]["TimeRange"];
        };
        /** 알람 상세 */
        AlertDetail: components["schemas"]["AlertFields"] & {
            /** @description 최근 순 200개까지. */
            activities: components["schemas"]["AlertActivity"][];
            /** @description 활동 전체 수. `activities`보다 크면 잘렸다. */
            activities_total: number;
            /** @description 주의 상자 한 줄(S30). 없으면 `null` — 룰에 `caution`이 없다, 건수가 보일 조건 미만이다, 계산이 실패했거나 시간 안에 끝나지 않았다. */
            caution: components["schemas"]["AlertCaution"] | null;
            evidence: components["schemas"]["AlertEvidence"];
            /** @description 최근 순 50개까지. */
            notifications: components["schemas"]["NotificationRecord"][];
        };
        /**
         * 알람 엔진이 살아 있나 (알람 경로 자체의 멈춤을 화면에)
         * @description server의 장애 판정 평가기(1초 주기, §4.4.1 — realtime 지연·수신 적체·통지 실패도 여기서 판정한다)가 **마지막으로 끝까지 돈** 시각이다. 판정 결과를
         *     PostgreSQL에 넘기지 못한 회차는 끝까지 돈 것으로 치지 않는다. 화면은 알람 목록 머리에 "마지막 판정 n초 전"을 보이고, `stale`이면 경고 색으로
         *     "알람 판정이 멈췄다 — 새 알람이 나지 않을 수 있다"를 보인다("알람이 없어 평온하다"로 읽지 않게). server 자신이 멈추면 이 API도 답하지 않으므로
         *     화면은 목록 요청 실패를 같은 경고로 보인다. 외부 감시 통지(server가 죽었을 때 밖으로 알리기)는 MVP 다음이다.
         *     server 판이 이 칸을 모르면(옛 판) 칸이 없다 — 화면은 표시를 숨긴다.
         *
         */
        AlertEngineStatus: {
            /** @description 마지막으로 끝까지 돈 판정 회차의 시각. server가 뜬 뒤 아직 한 번도 끝나지 않았으면 `null`. */
            evaluated_at: components["schemas"]["Timestamp"] | null;
            /** @description 판정 주기(초). 지금 1. */
            interval_seconds: number;
            /** @description `evaluated_at`이 주기의 10배(지금 10초)보다 오래됐거나, server가 뜬 지 10초가 지났는데 아직 `null`이다.
             *      */
            stale: boolean;
        };
        /**
         * 근거 구간 (AL-R13)
         * @description 관련 로그 검색으로 가는 조건. server가 룰 `filter` + `applies_to`(장비 유형) + 대상(장비면 `device_id`, 사이트면 `site_id`) + 묶음 키 값(`eq`)을 `and`로 묶고,
         *     기간은 `first_at`부터 `last_at` + 1초까지 **수신 시각**(`recv_time`)으로 준다. `health` 알람은 로그 조건이 없어 `filter`가 `null`이다
         *     (장비 로그 끊김은 화면이 장비 화면으로 간다).
         *
         */
        AlertEvidence: {
            /** @description IR 필터 노드(`spec/ir/filter.schema.json`). 그대로 `POST /api/v1/logs/search`의 `filter`에 넣는다. */
            filter: Record<string, unknown> | null;
            time_range: components["schemas"]["TimeRange"];
        };
        /**
         * 알람의 칸 (조합용 — 닫지 않는다)
         * @description `Alert`·`AlertDetail`이 함께 쓰는 칸. 닫는 일은 잎 스키마가 `unevaluatedProperties: false`로 한다(schema_composition_test.go).
         */
        AlertFields: {
            assignee: components["schemas"]["Actor"] | null;
            condition_state: components["schemas"]["ConditionState"];
            /**
             * Format: int64
             * @description 이 알람으로 묶인 발동의 이벤트 수 합(룰 `count_gte`를 넘은 뒤에도 계속 센다).
             */
            count: number;
            /**
             * Format: int64
             * @description 이 알람으로 묶인 **발동 횟수** — 알람을 만든 발동이 1, 같은 일로 다시 발동해 이 알람에 묶이거나 이 알람을 다시 열 때마다 +1. `kind: fire` 발동만 센다 — 억제 중 건수만 올리는 `update`, 해소 `clear`, 중복·무시는 세지 않는다(`count`만 바뀐다).
             *     화면의 "묶인 건수"다(CF-D12). `count`(이벤트 수 합)와 다르다. 출처: lead 2026-12-22, J31 #325 CF-D12.
             *
             */
            fire_count: number;
            /** @description 처음 발동 시각(조건을 처음 참으로 만든 로그의 수신 시각 — 로그 룰, 조건이 참이 된 시각 — 장애). */
            first_at: components["schemas"]["Timestamp"];
            group_values: components["schemas"]["GroupValue"][];
            handling_state: components["schemas"]["HandlingState"];
            id: components["schemas"]["AlertId"];
            /** @description 유지보수 창 안에서 생겼다 — 통지하지 않았다(AL-D3). */
            in_maintenance: boolean;
            kind: components["schemas"]["AlertRuleKind"];
            last_at: components["schemas"]["Timestamp"];
            /** @description realtime 재시작·밀림으로 **늦게 판정됐다**(alerting.md §4.2.4 */
            late_evaluated: boolean;
            /** @description 부모 알람 자리(AL-D14 — 인시던트는 설계하지 않는다). v0는 늘 `null`. */
            parent_alert_id?: components["schemas"]["AlertId"] | null;
            reopen_count: number;
            resolution?: components["schemas"]["AlertResolution"] | null;
            rule_id: components["schemas"]["AlertRuleId"];
            rule_title: string;
            /** @description 발동 당시 룰 판. */
            rule_version: number;
            /** @description 대상 값(장비 ID, 프로세스 이름[/instance], 채널 ID …). `tenant`면 테넌트 ID. */
            scope_id: string;
            /** @description 화면에 보일 이름(장비 이름 등). 모르면 `null`. */
            scope_name?: string | null;
            scope_type: components["schemas"]["AlertScopeType"];
            severity: components["schemas"]["Severity"];
            site_id?: number | null;
            tenant_id: number;
            updated_at: components["schemas"]["Timestamp"];
        };
        /** @description 알람 ID. 불투명 문자열. `summary`는 기간 요약 경로(`summarizeAlerts`, FX12)라 알람 ID가 되지 않는다(server는 22자 무작위 ID를 만든다). */
        AlertId: string;
        AlertListResponse: {
            alerts: components["schemas"]["Alert"][];
            engine?: components["schemas"]["AlertEngineStatus"];
            page: components["schemas"]["PageInfo"];
        };
        AlertMemoRequest: {
            text: string;
        };
        /** 통지 본문의 알람 */
        AlertNotice: {
            /** @description 콘솔의 알람 상세 주소 `{platform.http.public_url}/#/monitor/alerts?alert={id}`(info.description "콘솔 링크"). 설정이 없으면 `null`. */
            console_url: string | null;
            /** Format: int64 */
            count: number;
            first_at: components["schemas"]["Timestamp"];
            group_values: components["schemas"]["GroupValue"][];
            id: components["schemas"]["AlertId"];
            kind: components["schemas"]["AlertRuleKind"];
            last_at: components["schemas"]["Timestamp"];
            late_evaluated: boolean;
            /** @description `alert.severity_raised`일 때 이전 심각도. 아니면 `null`. */
            previous_severity?: components["schemas"]["Severity"] | null;
            rule_id: components["schemas"]["AlertRuleId"];
            rule_version: number;
            scope_id: string;
            scope_name?: string | null;
            scope_type: components["schemas"]["AlertScopeType"];
            severity: components["schemas"]["Severity"];
            site_id?: number | null;
            tenant_id: number;
            /** @description 룰 제목. */
            title: string;
        };
        /**
         * 통지 본문 (Webhook·화면 알림)
         * @description Webhook 본문(§4.9 #4)이자 화면 알림 메시지의 모양이다. **원본 로그를 담지 않는다**(§4.6). 같은 `schema_version` 안에서는 칸을 더하기만 한다.
         *     상한 16 KiB.
         *
         */
        AlertNotification: {
            /** @description `channel.test`면 `null`. */
            alert?: components["schemas"]["AlertNotice"] | null;
            /** @description `X-Webhook-Id`와 같다. 재시도해도 같다. */
            delivery_id: string;
            event: components["schemas"]["NotificationEvent"];
            /**
             * @description 본문 판. v0 계약에서 `1`. 칸을 지우거나 뜻을 바꿀 때만 올린다.
             * @constant
             */
            schema_version: 1;
            sent_at: components["schemas"]["Timestamp"];
        };
        /**
         * 기간 알람 요약 (FX12)
         * @description `summarizeAlerts`의 응답. 칸의 뜻은 그 경로 설명의 표다. 콘텐츠 원천 `alert_summary`의 결과 칸 이름이 이 속성 이름이다(spec/content/README.md §4.36).
         */
        AlertPeriodSummary: {
            from: components["schemas"]["Timestamp"];
            /** @description 기간에 해결된 알람의 평균 처리 시간(발생 → 해결, 초). 해결된 알람이 없으면 null */
            mean_resolve_seconds: number | null;
            /**
             * Format: int64
             * @description 기간 끝에 남은(해결되지 않은) 알람 수
             */
            open_at_end: number;
            /**
             * Format: int64
             * @description 기간에 새로 생긴 알람 수
             */
            raised: number;
            /**
             * Format: int64
             * @description 기간에 해결된 알람 수
             */
            resolved: number;
            to: components["schemas"]["Timestamp"];
        };
        AlertResolution: {
            at: components["schemas"]["Timestamp"];
            by: components["schemas"]["Actor"];
            reason: components["schemas"]["ResolutionReason"];
        };
        AlertResolveRequest: {
            memo?: string;
            /**
             * @description `auto`는 보낼 수 없다(`400`).
             * @enum {string}
             */
            reason: "fixed" | "false_positive" | "planned" | "other";
        };
        /**
         * 룰 (응답)
         * @description 기본 룰은 덮어쓰기를 **적용한 값**이고 `override`에 덮어쓴 칸만 따로 보인다. 기본 룰의 원래 형식은 콘텐츠(alert-rule.schema.json)다.
         *
         */
        AlertRule: {
            aggregation?: Record<string, unknown> | null;
            applies_to: "*" | string[];
            auto_resolve: boolean;
            channels: components["schemas"]["ChannelId"][];
            clear_filter?: Record<string, unknown> | null;
            condition?: Record<string, unknown> | null;
            created_at?: components["schemas"]["Timestamp"] | null;
            created_by?: string | null;
            /** @description 기본 룰의 **콘텐츠 값**(덮어쓰기를 적용하기 전, FC1). 덮어쓸 수 있는 칸(`AlertRuleOverride`)마다 원래 값을 준다 — 화면이
             *     칸 하나만 기본값으로 되돌리거나 "기본값과 다름"을 보일 수 있게. 사용자 룰은 늘 `null`(되돌릴 기본값이 없다).
             *     옛 server는 이 칸을 주지 않는다 — 없으면 화면은 칸 단위 되돌리기를 감춘다.
             *      */
            defaults?: components["schemas"]["AlertRuleDefaults"] | null;
            description?: string | null;
            enabled: boolean;
            evaluate_every?: components["schemas"]["Duration"] | null;
            filter?: Record<string, unknown> | null;
            group_by?: components["schemas"]["FieldName"][];
            health?: Record<string, unknown> | null;
            help?: string | null;
            id: components["schemas"]["AlertRuleId"];
            kind: components["schemas"]["AlertRuleKind"];
            /** @description 사용자 룰이 `periodic`이 된 이유(AL-D22 — 화면이 "주기(30초)" 옆에 한 줄로 보인다). `realtime`이면 빈 배열.
             *     v0 값(열린 값): `regex`(AL-D21) · `wildcard_form` · `window_too_long`(> 15분) · `too_many_group_keys`(> 2) · `aggregation` · `unsupported_op`.
             *      */
            kind_reasons: string[];
            origin: components["schemas"]["AlertRuleOrigin"];
            /** @description 기본 룰에 덮어쓴 칸(없으면 `null`). 사용자 룰은 늘 `null`. */
            override?: components["schemas"]["AlertRuleOverride"] | null;
            rule_version: number;
            scope: components["schemas"]["AlertScopeType"];
            severity: components["schemas"]["Severity"];
            status: components["schemas"]["AlertRuleStatus"];
            suppress: components["schemas"]["Duration"];
            threshold?: components["schemas"]["Threshold"] | null;
            title: string;
            updated_at?: components["schemas"]["Timestamp"] | null;
            updated_by?: string | null;
        };
        /**
         * 기본 룰의 콘텐츠 값 (덮어쓰기 전)
         * @description `AlertRuleOverride`의 칸마다 콘텐츠(alert-rule.schema.json)가 정한 값이다. 칸 하나를 기본값으로 되돌리려면 덮어쓰기
         *     본문에서 **그 칸을 빼고** `PUT .../override`로 다시 보낸다(덮어쓰기는 전체 바꾸기다). 남은 칸이 없으면 `DELETE .../override`.
         *     `enabled`는 콘텐츠 `default_enabled`, `channels`는 콘텐츠에 칸이 없어 늘 빈 배열(화면 알림만)이다. `threshold`는 건수 임계 룰만,
         *     `health_params`·`health_levels`는 `health` 룰만 값이 있고 아니면 `null`이다.
         *
         */
        AlertRuleDefaults: {
            channels: components["schemas"]["ChannelId"][];
            enabled: boolean;
            health_levels: unknown[] | null;
            health_params: Record<string, unknown> | null;
            suppress: components["schemas"]["Duration"];
            threshold: components["schemas"]["Threshold"] | null;
        };
        /**
         * @description 룰 ID. 기본 룰은 콘텐츠 ID(spec/content alert-rule.schema.json `AlertRuleId`, 예: `sys.device_log_gap`), 사용자 룰은 server가 발급하는
         *     `user.<번호>`(번호는 다시 쓰지 않는다). 지운 룰의 ID를 다른 룰이 받지 않게 — 옛 알람의 `rule_id`가 엉뚱한 룰을 가리키지 않는다.
         *
         * @example fw.mass_block_same_src
         * @example user.1024
         */
        AlertRuleId: string;
        /**
         * @description spec/content alert-rule.schema.json `AlertRuleKind`와 같은 값(AL-R7·AL-D17·AL-D22).
         * @enum {string}
         */
        AlertRuleKind: "realtime" | "periodic" | "health";
        AlertRuleListResponse: {
            page: components["schemas"]["PageInfo"];
            rules: components["schemas"]["AlertRule"][];
        };
        /**
         * @description `builtin` = 콘텐츠 기본 룰(지울 수 없다, 덮어쓰기만), `user` = 사용자 룰
         * @enum {string}
         */
        AlertRuleOrigin: "builtin" | "user";
        /**
         * 기본 룰 덮어쓰기
         * @description §4.4.2 "사용자 조정": 켜기/끄기, 임계, 채널, 억제 창만. `threshold`는 `realtime`·`periodic`(건수 임계) 룰에만, `health_params`·`health_levels`는 `health`
         *     룰에만 뜻이 있다(아니면 `422`). `health` 판정 이름(`check`)은 바꿀 수 없다.
         *
         */
        AlertRuleOverride: {
            channels?: components["schemas"]["ChannelId"][];
            enabled?: boolean;
            health_levels?: unknown[];
            health_params?: Record<string, unknown>;
            suppress?: components["schemas"]["Duration"];
            threshold?: components["schemas"]["Threshold"];
        };
        AlertRulePreviewRequest: {
            /**
             * @description 돌아볼 날 수. v0는 7만 받는다(AL-R12) — 자리만 둔다.
             * @default 7
             * @enum {integer}
             */
            days?: 7;
            rule: components["schemas"]["AlertRuleSpec"];
        };
        /** 미리보기 결과 (`Job.result`, 작업 종류 `alerting.preview`) */
        AlertRulePreviewResult: {
            /** @description 고정 버킷으로 셌다 — 실제(미끄럼 창)는 이보다 조금 많을 수 있다(§4.7). v0는 늘 `true`. */
            approximate: boolean;
            /** @description 실제로 센 기간(환산이면 24시간). */
            evaluated_range: components["schemas"]["TimeRange"];
            /** @description 처음 몇 건(최대 5) — 언제, 어느 키, 몇 건이었나. */
            examples: {
                at: components["schemas"]["Timestamp"];
                /** Format: int64 */
                count: number;
                group_values: components["schemas"]["GroupValue"][];
            }[];
            /** @description 60초 상한을 넘어 **지난 24시간 × 7**로 환산했다(AL-D26). 화면은 "환산"이라고 적는다. */
            extrapolated: boolean;
            /** @description 임계를 넘은 버킷 수(억제 창 적용 전). 묶기가 얼마나 줄였는지 보인다. */
            firings_total?: number;
            /** @description 롤업으로 셌나(필드가 모두 롤업 축 — §4.7 "비용"). 모르면 `null`. */
            from_rollup?: boolean | null;
            /** @description 이 초안이 저장되면 될 종류(AL-D22). 화면이 "실시간(5초)"·"주기(30초)"를 미리 보인다. */
            kind: components["schemas"]["AlertRuleKind"];
            kind_reasons?: string[];
            /** @description "지난 7일이었다면 이만큼 알림" — 억제 창을 적용한 뒤의 새 알람 수. */
            notifications_total: number;
            /** @description 날짜별 알림 수(UTC 날짜, 7개). 환산이면 하루 값을 7일에 같게 둔다. */
            per_day: {
                /** Format: date */
                date: string;
                notifications: number;
            }[];
            took_ms?: number | null;
            /** @description 가장 많이 걸린 묶음 키 5개. */
            top_keys: {
                group_values: components["schemas"]["GroupValue"][];
                notifications: number;
            }[];
        };
        /**
         * 사용자 룰 (만들기·고치기 본문)
         * @description spec/content alert-rule.schema.json과 **같은 칸**에서 콘텐츠 전용 칸(`version`·`id`·`rule_version`·`kind`·`help`·`default_enabled`·`health`·
         *     `auto_resolve`)을 빼고 `channels`·`enabled`를 더한 것이다. 사용자 룰은 `health`를 만들 수 없고 자동 해결이 없다(AL-D20).
         *     `kind`는 보내지 않는다 — server가 정한다(AL-D22). `filter`·`aggregation`·`clear_filter`의 모양은 IR JSON Schema로 검증한다(`x-json-schema`).
         *     본문 상한 256 KiB(`413`).
         *
         */
        AlertRuleSpec: {
            /** @description IR `Aggregation`(spec/ir aggregation.schema.json). 있으면 `periodic`이다. */
            aggregation?: Record<string, unknown>;
            /** @description `"*"` 또는 장비 유형 이름 목록(alert-rule.schema.json `AppliesTo`). */
            applies_to: "*" | string[];
            /** @description 화면 알림에 더해 보낼 채널(메일·Webhook). 비면 화면 알림만. */
            channels?: components["schemas"]["ChannelId"][];
            clear_filter?: Record<string, unknown>;
            condition?: Record<string, unknown>;
            description?: string;
            /** @default true */
            enabled?: boolean;
            evaluate_every?: components["schemas"]["Duration"];
            /** @description IR 필터 노드(검색 IR의 `filter` 그대로 — AL-R11). */
            filter: Record<string, unknown>;
            group_by?: components["schemas"]["FieldName"][];
            /**
             * @description `tenant`·`site`·`device`만(위협 룰).
             * @enum {string}
             */
            scope: "tenant" | "site" | "device";
            severity: components["schemas"]["Severity"];
            /** @description 억제 창. 생략하면 15분(AL-D6). */
            suppress?: components["schemas"]["Duration"];
            threshold?: components["schemas"]["Threshold"];
            title: string;
        };
        /**
         * 룰 적재 상태
         * @description `ok` 돌고 있다 / `key_limit_exceeded` 묶음 키 상한(기본 1만, AL-N8)을 넘어 새 키를 세지 않는다 / `not_loaded` 평가 엔진이 아직 이 판을 싣지 않았다 /
         *     `unavailable` 그 장비 유형 장비가 없다 / `error` 싣지 못했다(`message`). `disabled` 꺼져 있다.
         *
         */
        AlertRuleStatus: {
            key_limit?: number | null;
            keys_tracked?: number | null;
            last_fired_at?: components["schemas"]["Timestamp"] | null;
            message?: string | null;
            /** @enum {string} */
            state: "ok" | "key_limit_exceeded" | "not_loaded" | "unavailable" | "error" | "disabled";
        };
        /**
         * @description spec/content alert-rule.schema.json `AlertScopeType`와 같은 값(AL-R5).
         * @enum {string}
         */
        AlertScopeType: "tenant" | "site" | "device" | "listener" | "process" | "log_type" | "channel" | "report";
        AlertTransitionRequest: {
            /** @description 전이와 함께 남길 메모(선택). */
            memo?: string;
        };
        /** @description 채널 ID. server가 발급한다. 불투명 문자열. */
        ChannelId: string;
        /**
         * 시험 발송 결과
         * @description 사람 말로 다음 행동을 알려 주려고 **분류**를 준다. 받는 쪽 응답 본문은 담지 않는다.
         *     `category`(열린 값): `dns`(이름 풀이) · `connect_refused` · `timeout`(3초) · `tls`(인증서 검증) · `address_blocked`(링크 로컬·루프백 — 보낼 때 이름 풀이 결과로 다시 본다) ·
         *     `http_status`(2xx 아님, 3xx 포함) · `smtp_rejected` · `auth_failed`. 성공이면 `null`.
         *
         */
        ChannelTestResult: {
            attempted_at: components["schemas"]["Timestamp"];
            category?: string | null;
            latency_ms?: number | null;
            /** @description 사람이 읽는 한 줄. 비밀 값·응답 본문을 담지 않는다. */
            message?: string | null;
            /** @enum {string} */
            result: "delivered" | "failed";
            status_code?: number | null;
        };
        /**
         * @description 채널 종류. **열거로 닫지 않는다**(AL-D13). v0 값: `email`·`webhook`·`console`(화면 알림 — 만들지 않는다, info.description "통지").
         *
         * @example email
         * @example webhook
         */
        ChannelType: string;
        /**
         * @description 조건 상태(엔진). `active` 진행 중 / `cleared` 해소됨(연속 2번 평가에서 사라짐 — AL-D7, 또는 `clear_filter` — AL-D24).
         * @enum {string}
         */
        ConditionState: "active" | "cleared";
        /**
         * 페이징 커서
         * @description 불투명 문자열. 클라이언트가 만들거나 해석하지 않는다.
         */
        Cursor: string;
        /** @description 장비 유형 코드(레코드 `device_type` uint32). 내장 1~999, 사용자 정의 1000 이상. 0은 미지정이라 쓰지 않는다. */
        DeviceTypeCode: number;
        /** @description spec/content alert-rule.schema.json `Duration`과 같은 모양(`1m`, `15m`). */
        Duration: string;
        /**
         * 메일 채널 설정
         * @description SMTP 릴레이(§4.6). `password`는 **쓰기 전용**이다 — 응답·로그·감사에 나오지 않고 저장 때 암호화한다(AL-N9). 응답은 `password_set`만 준다.
         *
         */
        EmailChannelConfig: {
            /** Format: email */
            from_address: string;
            password?: string;
            /** @description 응답에만. 비밀번호가 저장돼 있나. */
            readonly password_set?: boolean;
            recipients: string[];
            /** @description 릴레이 호스트(IP 또는 이름). 고객 내부망 주소를 허용한다(AL-N4). */
            smtp_host: string;
            smtp_port: number;
            starttls: boolean;
            username?: string | null;
        };
        /**
         * 필드 이름
         * @description 공통 모델 필드 이름 (A 흐름, schema/model). 유효한 이름 집합은 스키마 레지스트리가
         *     소유한다. 여기서는 문자 규칙만 정한다 (spec/ir/common.schema.json과 같은 규칙).
         *
         */
        FieldName: string;
        /**
         * 발동 한 건 (realtime → server)
         * @description `kind`:
         *     - `fire` — 임계를 넘었다(미끄럼 창 `count_gte`번째 로그를 본 순간). 바로 보낸다.
         *     - `update` — 억제 창 동안 같은 키에 더 온 건수. 10초마다 모아 보낸다(§4.3.3).
         *     - `clear` — 조건 해소: 연속 2번 평가에서 창 건수가 `count_gte` 아래(AL-D7), 또는 `clear_filter`에 맞는 로그(AL-D24 — `memo`에 "종료 로그").
         *     server는 `fire`에 열린 알람이 없을 때만 새 알람을 만들고, `update`·`clear`에 열린 알람이 없으면 무시한다(`outcome: ignored`).
         *
         */
        Firing: {
            /**
             * Format: int64
             * @description `fire`면 발동 순간 창 안의 건수, `update`면 지난 보고 뒤 더 온 건수, `clear`면 0.
             */
            count: number;
            /** @description realtime이 판정한 시각. */
            evaluated_at: components["schemas"]["Timestamp"];
            /** @description 멱등 키. realtime이 만든다(프로세스 시작 시각 + 순번 등 — 재시작해도 겹치지 않게). */
            firing_id: string;
            /** @description 이 보고가 덮는 첫 로그의 수신 시각(5초 측정의 시작 t0 — §4.2.1). */
            first_recv_time: components["schemas"]["Timestamp"];
            group_values: components["schemas"]["GroupValue"][];
            /** @enum {string} */
            kind: "fire" | "update" | "clear";
            last_recv_time: components["schemas"]["Timestamp"];
            /**
             * @description 재시작·밀림 뒤 따라잡으며 판정했다(§4.2.4
             * @default false
             */
            late?: boolean;
            /** @description `clear`의 사유 한 줄(예: 종료 로그). 원본 로그를 담지 않는다. */
            memo?: string | null;
            rule_id: components["schemas"]["AlertRuleId"];
            rule_version: number;
            /** @description 룰 `scope`의 값 — `tenant`면 테넌트 ID, `site`면 site ID, `device`면 device ID(10진수). */
            scope_id: string;
            site_id?: number | null;
            tenant_id: number;
        };
        FiringBatch: {
            firings: components["schemas"]["Firing"][];
            instance?: string;
            process: components["schemas"]["ProcessName"];
            /**
             * Format: int64
             * @description realtime이 지금 적용한 룰 리비전. server는 이보다 새 판의 룰로 판정된 것처럼 다루지 않는다(`rule_version`으로 본다).
             */
            rule_revision: number;
            sent_at: components["schemas"]["Timestamp"];
        };
        FiringBatchResult: {
            /** @description `firings`와 같은 순서. */
            results: {
                alert_id?: components["schemas"]["AlertId"] | null;
                firing_id: string;
                /**
                 * @description `opened` 새 알람(통지) / `grouped` 열린 알람에 묶음 / `reopened` 억제 창 안 재발로 다시 엶 / `severity_raised` / `maintenance` 유지보수 창이라 통지 안 함 /
                 *     `cleared` 조건 해소 / `duplicate` 같은 `firing_id`를 이미 받았다 / `ignored` 열린 알람이 없거나 룰이 꺼졌다·지워졌다
                 *
                 * @enum {string}
                 */
                outcome: "opened" | "grouped" | "reopened" | "severity_raised" | "maintenance" | "cleared" | "duplicate" | "ignored";
            }[];
        };
        /**
         * 묶음 키 값 하나
         * @description `group_by` 필드 하나의 값. 값은 문자열로 정규화한다(IP 축약, 정수 10진수). **적대적 입력**에서 온 값이다 — 256자에서 자르고 화면은 글자로만 보인다.
         *
         */
        GroupValue: {
            field: components["schemas"]["FieldName"];
            value: string;
        };
        /**
         * @description 처리 상태(사람) — info.description "상태 모델".
         * @enum {string}
         */
        HandlingState: "new" | "acknowledged" | "assigned" | "resolved";
        /** 작업 */
        Job: {
            /** @description 몇 번째 실행인가. 재시작 복구로 다시 돌면 늘어난다(ADR-0007 §결정 4).
             *     **1보다 크면 앞선 시도가 끊겼다는 뜻**이라 화면이 알려 주는 편이 낫다.
             *      */
            attempt?: number;
            created_at: components["schemas"]["Timestamp"];
            /** @description 만든 주체 ID (사용자 또는 API 클라이언트) */
            created_by: string;
            error?: components["schemas"]["JobError"] | null;
            finished_at?: components["schemas"]["Timestamp"] | null;
            id: components["schemas"]["JobId"];
            kind: components["schemas"]["JobKind"];
            progress?: components["schemas"]["JobProgress"] | null;
            /** @description 끝난 작업의 결과. 모양은 **작업 종류마다 다르다** — 내보내기는
             *     `ExportJobResult`(data-query.yaml 아님, 아래 참고)다. 끝나지 않았으면 `null`.
             *      */
            result?: Record<string, unknown> | null;
            started_at?: components["schemas"]["Timestamp"] | null;
            state: components["schemas"]["JobState"];
        };
        /** 실패 이유 */
        JobError: {
            /** @description 기계가 보는 이유. `Problem.code`와 같은 형식이다 */
            code: string;
            /** @description 사람이 보는 이유. **비밀정보를 담지 않는다** */
            message: string;
        };
        /** @description 작업 ID. 불투명 문자열이다 */
        JobId: string;
        /**
         * @description 작업 종류. `<도메인>.<동작>` 형식이고, **platform-job은 이 값의 의미를 모른다**
         *     (ADR-0007 §결정 1 — 종류별 핸들러가 등록한다).
         *
         * @example logs.export
         */
        JobKind: string;
        /** 진행률 */
        JobProgress: {
            /** @description 지금까지 처리한 양 */
            done: number;
            /** @description 전체. **모를 수 있다** — 내보내기는 다 뽑아 보기 전에는 바이트 수를 모른다(추정치만 안다).
             *     모르면 `null`이고, 화면은 그때 퍼센트 대신 처리량만 보인다.
             *      */
            total?: number | null;
            unit: components["schemas"]["JobProgressUnit"];
        };
        /**
         * @description 진행률 단위. 작업 종류가 정한다
         * @enum {string}
         */
        JobProgressUnit: "bytes" | "rows" | "targets";
        /**
         * @description ADR-0007 §결정 1의 상태
         * @enum {string}
         */
        JobState: "pending" | "running" | "succeeded" | "partially_succeeded" | "failed" | "cancelled";
        /**
         * 잃은 구간 (FW-D2, spec/journal/streams.md §3.5)
         * @description 소비자가 따라잡기 전에 지워진 구간. `forward-*`·`realtime`만 남은 가장 오래된 위치로 건너뛰며 받는다(streams.md §3.5 "잃은 구간 알림"을 그대로 옮긴다).
         *     건수는 offset 차이라 "못 보낸·평가 못 한 건수"로는 **상한**이다(범위 밖 레코드도 섞여 있다 — 화면은 "약 N건"). 같은 구간을 다시 받으면
         *     `(generation, from_offset)`으로 합친다(큰 `to_offset`).
         *
         */
        JournalGap: {
            detected_at: components["schemas"]["Timestamp"];
            /**
             * Format: int64
             * @description 잃은 첫 offset(포함).
             */
            from_offset: number;
            /** @description 잃은 구간의 시작 시각 — **장비 발생 시각(`event_time`) 기준 근사**(streams.md §3.5 `from_time_us`). 모르면 `null`. */
            from_time?: components["schemas"]["Timestamp"] | null;
            /** @description 세대 ID(spec/journal/segment-format.md §8.1) — 16바이트 무작위 값을 소문자 16진수 32자로 쓴다. 모르면 `null`. */
            generation?: string | null;
            /** Format: int64 */
            records: number;
            /**
             * Format: int64
             * @description 잃은 끝 offset(제외) — 건너뛰어 다시 읽기 시작한 곳.
             */
            to_offset: number;
            to_time?: components["schemas"]["Timestamp"] | null;
        };
        /**
         * 유지보수 창 (응답)
         * @description `MaintenanceWindowSpec`의 칸 + server가 붙이는 칸.
         */
        MaintenanceWindow: {
            created_at: components["schemas"]["Timestamp"];
            created_by: components["schemas"]["Actor"];
            ends_at: components["schemas"]["Timestamp"];
            id: components["schemas"]["MaintenanceWindowId"];
            reason: string | null;
            scope_id: string | null;
            /** @description 테넌트 전체면 `null`. */
            scope_type: components["schemas"]["AlertScopeType"] | null;
            starts_at: components["schemas"]["Timestamp"];
            /**
             * @description 지금 시각 기준 — `scheduled` 시작 전 / `active` 진행 중 / `ended` 끝남
             * @enum {string}
             */
            state: "scheduled" | "active" | "ended";
            updated_at?: components["schemas"]["Timestamp"] | null;
        };
        /**
         * Format: int64
         * @description 유지보수 창 번호. server가 발급하고 다시 쓰지 않는다.
         */
        MaintenanceWindowId: number;
        MaintenanceWindowListResponse: {
            page: components["schemas"]["PageInfo"];
            windows: components["schemas"]["MaintenanceWindow"][];
        };
        /**
         * 유지보수 창 (요청)
         * @description 단발 창(AL-D27). `scope_type`·`scope_id`는 함께 주거나 함께 뺀다(빼면 테넌트 전체) — 짝이 안 맞으면 `422 data.alerting.maintenance-rejected`.
         *
         */
        MaintenanceWindowSpec: {
            /** @description 끝(제외). `starts_at`보다 뒤. */
            ends_at: components["schemas"]["Timestamp"];
            /** @description 사유(화면 표시, 예 "방화벽 교체"). 적대적 입력처럼 다룬다 — 화면은 글자로만 보인다. */
            reason?: string | null;
            /** @description 대상 값(`Alert.scope_id`와 같은 값 공간 — 장비 ID 10진수, 프로세스 이름 …). */
            scope_id?: string | null;
            scope_type?: components["schemas"]["AlertScopeType"] | null;
            starts_at: components["schemas"]["Timestamp"];
        };
        /** 채널 (응답, 비밀 값 없음) */
        NotificationChannel: {
            channel_type: components["schemas"]["ChannelType"];
            created_at?: components["schemas"]["Timestamp"] | null;
            email?: components["schemas"]["EmailChannelConfig"];
            enabled: boolean;
            id: components["schemas"]["ChannelId"];
            last_test?: components["schemas"]["ChannelTestResult"] | null;
            name: string;
            updated_at?: components["schemas"]["Timestamp"] | null;
            webhook?: components["schemas"]["WebhookChannelConfig"];
        };
        NotificationChannelListResponse: {
            channels: components["schemas"]["NotificationChannel"][];
        };
        /**
         * 채널 (만들기·고치기 본문)
         * @description `channel_type`에 맞는 설정 하나만 담는다 — `email`이면 `email`, `webhook`이면 `webhook`. 만들 때 Webhook은 `signing_secret`이 필수다.
         */
        NotificationChannelSpec: {
            channel_type: components["schemas"]["ChannelType"];
            email?: components["schemas"]["EmailChannelConfig"];
            /** @default true */
            enabled?: boolean;
            name: string;
            webhook?: components["schemas"]["WebhookChannelConfig"];
        };
        /**
         * @description `alert.opened` 새 알람(억제 창 밖 발동) / `alert.severity_raised` 열린 알람의 심각도가 올랐다(AL-D23) / `channel.test` 시험 발송.
         *     값 추가는 같은 `schema_version`에서 허용한다 — 받는 쪽은 모르는 값을 무시한다.
         *
         * @example alert.opened
         * @example alert.severity_raised
         * @example channel.test
         */
        NotificationEvent: string;
        /**
         * 통지 한 번의 기록
         * @description alerting.md §4.8 `notification_log`. AL-N5 측정의 근거 자료. 비밀 값·응답 본문을 담지 않는다.
         */
        NotificationRecord: {
            at: components["schemas"]["Timestamp"];
            /** @description 몇 번째 시도(1부터). */
            attempt: number;
            /** @description 채널 ID. 화면 알림은 `console`. */
            channel_id: string;
            channel_type: components["schemas"]["ChannelType"];
            /** @description `ChannelTestResult.category`와 같은 값 공간. 성공이면 `null`. */
            error_code?: string | null;
            event?: components["schemas"]["NotificationEvent"];
            latency_ms?: number | null;
            /**
             * @description `delivered` 넘김(2xx·SMTP 250·화면 송신) / `failed` 실패(재시도 예정이거나 끝) / `skipped` 보내지 않음(유지보수 창 등)
             * @enum {string}
             */
            result: "delivered" | "failed" | "skipped";
            /** @description HTTP 상태 코드 또는 SMTP 응답 코드. */
            status_code?: number | null;
        };
        /** 페이지 정보 */
        PageInfo: {
            has_more: boolean;
            /** @description 다음 페이지 커서. 더 없으면 `null`이다. */
            next_cursor?: components["schemas"]["Cursor"] | null;
        };
        /**
         * 오류 (RFC 9457)
         * @description `application/problem+json` 본문. RFC 9457은 확장 멤버를 허용하므로
         *     `additionalProperties`를 막지 않는다. 다만 `request_id`와 `errors`는 여기서 이름을 고정한다.
         *
         * @example {
         *       "type": "urn:problem:data.query.dsl-parse-error",
         *       "title": "검색 DSL을 해석할 수 없다",
         *       "status": 400,
         *       "detail": "AND 뒤에 조건이 없다",
         *       "request_id": "01JD8X2Q3V4W5Y6Z7A8B9C0D1E",
         *       "errors": [
         *         {
         *           "column": 23,
         *           "reason": "조건이 와야 한다",
         *           "snippet": "action = deny AND"
         *         }
         *       ]
         *     }
         */
        Problem: {
            /** @description 이 요청에 한정된 설명. 내부 구조나 스택트레이스를 담지 않는다. */
            detail?: string;
            /** @description 위치가 있는 세부 오류. DSL 파싱 오류가 여기에 열 번호를 담는다. */
            errors?: components["schemas"]["ProblemItem"][];
            /** Format: uri-reference */
            instance?: string;
            /** @description 응답 헤더 `X-Request-Id`와 같은 값. */
            request_id?: string;
            status: number;
            /** @description 사람이 읽는 짧은 요약. 같은 `type`이면 같은 문장을 쓴다. */
            title: string;
            /**
             * Format: uri
             * @description 문제 유형 URN. 등록부는 info.description §1에 있다.
             * @default about:blank
             * @example urn:problem:data.query.time-range-required
             */
            type: string;
        };
        /** 세부 오류 한 건 */
        ProblemItem: {
            /** @description DSL 문자열의 열 번호. 1부터 센다. H1의 파싱 오류가 이 값을 채운다. */
            column?: number;
            /** @description 문제가 된 필드 이름. */
            field?: string;
            /** @description DSL 문자열의 줄 번호. 1부터 센다. */
            line?: number;
            /**
             * @description 요청 본문 안의 위치 (RFC 6901 JSON Pointer).
             * @example /ir/filter/nodes/1/value
             */
            pointer?: string;
            /** @description 사람이 읽는 이유. */
            reason: string;
            /** @description 문제가 된 부분의 짧은 발췌. */
            snippet?: string;
        };
        /**
         * 프로세스 이름
         * @description 지표의 원천 프로세스. 배포물 이름이 아니라 **역할 이름**을 쓴다
         *     (`clips-` 접두어를 붙이지 않는다, ADR-0008).
         *     이름 추가는 같은 메이저 버전에서 허용한다.
         *
         * @example ingest
         * @example journal
         * @example store-clickhouse
         * @example store-lucene
         * @example server
         * @example realtime
         * @example forwarder
         */
        ProcessName: string;
        /** realtime이 평가할 룰 하나 */
        RealtimeRule: {
            clear_filter?: Record<string, unknown> | null;
            /** @description `applies_to`를 푼 장비 유형 코드. `null`이면 모든 장비(`"*"`). 레코드 헤더 `device_type`으로 먼저 거른다. */
            device_type_codes: number[] | null;
            /** @description IR 필터(§4.3.2 범위로 server가 이미 검사했다). realtime은 다시 검사하고 범위 밖이면 그 룰만 싣지 않고 상태에 `error`로 보인다. */
            filter: Record<string, unknown>;
            group_by: components["schemas"]["FieldName"][];
            rule_id: components["schemas"]["AlertRuleId"];
            rule_version: number;
            /**
             * @description `tenant`·`site`·`device` — 센 단위(info "묶기"). `site`면 레코드 `site_id`, `device`면 `device_id`가 묶음 키 앞에 붙는다.
             * @enum {string}
             */
            scope: "tenant" | "site" | "device";
            /** @description 억제 창(초). 발동 뒤 같은 키는 이 동안 `fire`를 다시 보내지 않고 `update`로 건수만 올린다(§4.3.3). */
            suppress_seconds: number;
            /** @description 이 룰을 평가할 테넌트. 레코드의 `tenant_id`가 같을 때만 센다(ADR-0002). 기본 룰은 테넌트마다 한 행이다(덮어쓰기가 테넌트별이라). */
            tenant_id: number;
            threshold: components["schemas"]["Threshold"];
        };
        /**
         * 실시간 룰 스냅샷 (server → realtime)
         * @description 켜진 `realtime` 룰 **전부**(모든 테넌트)를 덮어쓰기를 적용한 값으로 담는다. 룰 내용은 server가 풀어서 준다 — 장비 유형 이름은 코드로,
         *     억제 창은 초로. realtime은 PostgreSQL을 모른다. 무결성 `digest`는 ingest-config.yaml "무결성"과 같은 방법(RFC 8785 + SHA-256)이다.
         *
         */
        RealtimeRuleSnapshot: {
            created_at: components["schemas"]["Timestamp"];
            digest: string;
            /** @description 룰 하나가 기억하는 묶음 키 수 상한(AL-N8, 기본 10,000, 설정 `data.alerting.realtime.key_limit`). */
            key_limit: number;
            /**
             * Format: int64
             * @description 알람 룰 리비전(증가만). 수신 설정 리비전과 **따로**다 — 룰을 바꿀 때 수신 해석 번호가 오를 이유가 없다(FW-D7과 같은 이유).
             */
            revision: number;
            rules: components["schemas"]["RealtimeRule"][];
        };
        /** realtime 룰 상태 (realtime → server) */
        RealtimeRuleState: {
            /**
             * Format: int64
             * @description 지금 평가에 쓰는 룰 리비전. 스냅샷을 아직 못 받았으면 `null`(그동안 아무 룰도 평가하지 않는다).
             */
            applied_revision: number | null;
            collected_at: components["schemas"]["Timestamp"];
            /** @description 잃은 구간, 최근 20개(최근 순). realtime은 이 기록을 남긴 **뒤** 건너뛴 위치를 커밋한다(streams.md §3.5 "커밋"). */
            gaps?: components["schemas"]["JournalGap"][];
            /**
             * Format: int64
             * @description realtime이 따라잡기 전에 지워져 **평가하지 못한** 구간의 누적 수(spec/journal/streams.md §3.5 — realtime은 멈추지 않고 건너뛴다).
             *     "실시간 알람 누락 구간" 시스템 알람의 입력이다 — 그 알람의 조건·심각도는 alerting.md가 아직 정하지 않았다(S24 PR "남은 문제").
             *
             */
            gaps_total?: number;
            instance?: string;
            /** @description 마지막 스냅샷 적용 실패 이유(digest 불일치 등). 성공이면 `null`. */
            last_error?: string | null;
            process: components["schemas"]["ProcessName"];
            rules: {
                error?: string | null;
                /**
                 * Format: int64
                 * @description 키 상한 때문에 세지 않은 새 키의 누적 수.
                 */
                keys_dropped_total?: number;
                keys_tracked?: number;
                last_fired_at?: components["schemas"]["Timestamp"] | null;
                rule_id: components["schemas"]["AlertRuleId"];
                rule_version: number;
                /**
                 * @description AlertRuleStatus.state의 부분 집합.
                 * @enum {string}
                 */
                state: "ok" | "key_limit_exceeded" | "error";
                tenant_id: number;
            }[];
        };
        /**
         * @description 해결 사유(§4.5): `fixed` 조치함 / `false_positive` 오탐 / `planned` 예정된 작업 / `other` 기타 / `auto` 조건 해소로 자동 해결(AL-D20, 사람이 고르지 못한다)
         * @enum {string}
         */
        ResolutionReason: "fixed" | "false_positive" | "planned" | "other" | "auto";
        /**
         * @description spec/content alert-rule.schema.json `Severity`와 **같은 값**이다(spec/verify가 대조한다). OCSF `severity_id` 1~6의 이름(AL-D5).
         *
         * @enum {string}
         */
        Severity: "informational" | "low" | "medium" | "high" | "critical" | "fatal";
        /** @description spec/content alert-rule.schema.json `Threshold`와 같은 모양. */
        Threshold: {
            count_gte: number;
            window: components["schemas"]["Duration"];
        };
        /**
         * 시간 범위
         * @description 반열린 구간 `[from, to)`. **생략할 수 없다** (docs/architecture.md §5.2).
         *     spec/ir/common.schema.json의 `TimeRange`와 같은 모양이다.
         *     v0는 절대 시각만 받는다. 상대 시각은 클라이언트가 풀어서 보낸다.
         *
         */
        TimeRange: {
            /**
             * @default event_time
             * @enum {string}
             */
            field?: "event_time" | "recv_time";
            from: components["schemas"]["Timestamp"];
            to: components["schemas"]["Timestamp"];
        };
        /**
         * 시각 (RFC 3339 UTC)
         * Format: date-time
         * @example 2026-12-01T00:00:00Z
         */
        Timestamp: string;
        /**
         * Webhook 채널 설정
         * @description info.description "Webhook 발신"의 안전 규칙을 따른다. 시간 상한 3초는 고정이다(§4.6). `signing_secret`과 `headers`의 **값**은 쓰기 전용이다 —
         *     추가 헤더에 토큰을 넣는 경우가 흔해서다(AL-N9). 응답은 `signing_secret_set`과 `header_names`만 준다.
         *
         */
        WebhookChannelConfig: {
            /**
             * @description `http://`를 허용한다(명시적으로 켤 때만 — §4.6).
             * @default false
             */
            allow_http?: boolean;
            /** @description 응답에만. 저장된 추가 헤더의 이름. */
            readonly header_names?: string[];
            /** @description 추가 헤더(이름 → 값). `Content-Type`, `X-Webhook-*`, `Host`, `Content-Length`는 둘 수 없다(`422`). */
            headers?: {
                [key: string]: string;
            };
            /** @description 서명 키(HMAC-SHA256). 만들 때 필수, 고칠 때 생략하면 그대로. */
            signing_secret?: string;
            readonly signing_secret_set?: boolean;
            /** Format: uri */
            url: string;
        };
    };
    responses: {
        /** @description 전이 뒤의 알람(이미 그 상태여서 바뀌지 않았어도 200) */
        AlertTransitioned: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/json": components["schemas"]["Alert"];
            };
        };
        /** @description 요청이 명세와 맞지 않다 */
        BadRequest: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 현재 상태와 충돌한다 */
        Conflict: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 권한이 없다 */
        Forbidden: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 서버 오류 */
        InternalError: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 리소스가 없다 */
        NotFound: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 요청 본문이 크기 상한을 넘었다 (§7). 같은 요청을 다시 보내지 않는다 */
        PayloadTooLarge: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 하위 구성요소를 쓸 수 없다 */
        ServiceUnavailable: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 클라이언트별 상한 초과 */
        TooManyRequests: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 인증이 없거나 유효하지 않다 */
        Unauthorized: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
        /** @description 모양은 맞지만 실행할 수 없다 (상한 초과, 미지원 기능) */
        UnprocessableEntity: {
            headers: {
                "X-Request-Id": components["headers"]["XRequestId"];
                [name: string]: unknown;
            };
            content: {
                "application/problem+json": components["schemas"]["Problem"];
            };
        };
    };
    parameters: {
        AlertId: components["schemas"]["AlertId"];
        ChannelId: components["schemas"]["ChannelId"];
        Cursor: components["schemas"]["Cursor"];
        Limit: number;
        MaintenanceWindowId: components["schemas"]["MaintenanceWindowId"];
        /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
        RequestId: string;
        RuleId: components["schemas"]["AlertRuleId"];
    };
    requestBodies: never;
    headers: {
        /** @description 요청 추적 ID. 요청에 있으면 그대로, 없으면 서버가 만들어 돌려준다. */
        XRequestId: string;
    };
    pathItems: never;
}
export type $defs = Record<string, never>;
export interface operations {
    listAlertRules: {
        parameters: {
            query?: {
                cursor?: components["parameters"]["Cursor"];
                enabled?: boolean;
                kind?: components["schemas"]["AlertRuleKind"];
                limit?: components["parameters"]["Limit"];
                origin?: components["schemas"]["AlertRuleOrigin"];
            };
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 룰 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["AlertRuleListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
        };
    };
    createAlertRule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["AlertRuleSpec"];
            };
        };
        responses: {
            /** @description 만든 룰 */
            201: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["AlertRule"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    getAlertRule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                ruleId: components["parameters"]["RuleId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 룰 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["AlertRule"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
        };
    };
    updateAlertRule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                ruleId: components["parameters"]["RuleId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["AlertRuleSpec"];
            };
        };
        responses: {
            /** @description 고친 룰 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["AlertRule"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    deleteAlertRule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                ruleId: components["parameters"]["RuleId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 지웠다 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
        };
    };
    putAlertRuleOverride: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                ruleId: components["parameters"]["RuleId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["AlertRuleOverride"];
            };
        };
        responses: {
            /** @description 덮어쓰기를 적용한 룰 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["AlertRule"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    deleteAlertRuleOverride: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                ruleId: components["parameters"]["RuleId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 기본값으로 되돌린 룰 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["AlertRule"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
        };
    };
    previewAlertRule: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["AlertRulePreviewRequest"];
            };
        };
        responses: {
            /** @description 작업을 만들었다. 진행·결과·취소는 `GET·DELETE /api/v1/jobs/{jobId}` */
            202: {
                headers: {
                    /** @description `/api/v1/jobs/{jobId}` */
                    Location?: string;
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["Job"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            409: components["responses"]["Conflict"];
            413: components["responses"]["PayloadTooLarge"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    listAlerts: {
        parameters: {
            query?: {
                /** @description 담당자 사용자 ID. `me`는 요청한 사용자다. */
                assignee?: string;
                condition_state?: components["schemas"]["ConditionState"];
                cursor?: components["parameters"]["Cursor"];
                /** @description 이 장비 유형 코드 중 하나에 **룰이 걸린** 알람만(FC1). 여러 번 줄 수 있다(`?device_type_code=1&device_type_code=2`).
                 *     생략하면 모든 알람. 알람에는 장비 유형 칸이 없어 **룰의 `applies_to`** 로 고른다: `applies_to`를 코드로 푼 목록이
                 *     요청 코드와 하나라도 겹치는 룰(기본·사용자 모두)의 알람이다. `"*"` 룰의 알람은 들지 않는다 — 어느 유형의 알람인지
                 *     룰로 알 수 없다. 이름을 코드로 풀 수 없는 룰(지금은 평가하지 않는 룰)의 알람도 들지 않는다. 지운 룰의 알람은
                 *     룰이 없어 들지 않는다. `rule_id`와 함께 주면 둘 다 맞는 알람이다.
                 *     화면은 장비 유형 탭 보드의 알람 위젯에서 보드의 유형 코드를 넣는다(spec/content/README.md §4.35 — `devices/status`의
                 *     같은 이름 인자와 같은 모양). 등록되지 않았거나 폐기된 코드는 오류가 아니다 — 그 코드에 걸린 룰이 없을 뿐이다.
                 *      */
                device_type_code?: components["schemas"]["DeviceTypeCode"][];
                from?: components["schemas"]["Timestamp"];
                /** @description 처리 상태. 여러 번 줄 수 있다. 생략하면 모두. */
                handling_state?: components["schemas"]["HandlingState"][];
                kind?: components["schemas"]["AlertRuleKind"][];
                limit?: components["parameters"]["Limit"];
                rule_id?: components["schemas"]["AlertRuleId"];
                /** @description `scope_type`과 함께만 뜻이 있다. */
                scope_id?: string;
                scope_type?: components["schemas"]["AlertScopeType"];
                severity?: components["schemas"]["Severity"][];
                sort?: "severity" | "last_at" | "first_at";
                to?: components["schemas"]["Timestamp"];
            };
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 알람 목록 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["AlertListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getAlert: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 알람 상세 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["AlertDetail"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            500: components["responses"]["InternalError"];
        };
    };
    ackAlert: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["AlertTransitionRequest"];
            };
        };
        responses: {
            200: components["responses"]["AlertTransitioned"];
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
        };
    };
    assignAlert: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["AlertAssignRequest"];
            };
        };
        responses: {
            200: components["responses"]["AlertTransitioned"];
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            /** @description 담당자가 없는 사용자이거나 알람을 처리할 권한이 없다(`data.alerting.invalid-assignee`) */
            422: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/problem+json": components["schemas"]["Problem"];
                };
            };
        };
    };
    addAlertMemo: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["AlertMemoRequest"];
            };
        };
        responses: {
            /** @description 덧붙인 활동 */
            201: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["AlertActivity"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            413: components["responses"]["PayloadTooLarge"];
        };
    };
    reopenAlert: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        requestBody?: {
            content: {
                "application/json": components["schemas"]["AlertTransitionRequest"];
            };
        };
        responses: {
            200: components["responses"]["AlertTransitioned"];
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
        };
    };
    resolveAlert: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                alertId: components["parameters"]["AlertId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["AlertResolveRequest"];
            };
        };
        responses: {
            200: components["responses"]["AlertTransitioned"];
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
        };
    };
    summarizeAlerts: {
        parameters: {
            query: {
                /** @description 목록(`listAlerts`)의 같은 인자와 같은 뜻이다(FC1 — 룰 `applies_to`로 고른다, `"*"` 룰의 알람은 들지 않는다).
                 *     보고서의 장비 유형 탭 보드가 보드의 유형 코드를 넣는다.
                 *      */
                device_type_code?: components["schemas"]["DeviceTypeCode"][];
                /** @description 기간 시작(포함). */
                from: components["schemas"]["Timestamp"];
                /** @description 룰 종류. 여러 번 줄 수 있다. 생략하면 모두. */
                kind?: components["schemas"]["AlertRuleKind"][];
                /** @description 기간 끝(제외). `from`보다 뒤이고, 기간은 400일 이하다(넘으면 400). */
                to: components["schemas"]["Timestamp"];
            };
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 기간 알람 요약 */
            200: {
                headers: {
                    "X-Request-Id": components["headers"]["XRequestId"];
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["AlertPeriodSummary"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            500: components["responses"]["InternalError"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    listMaintenanceWindows: {
        parameters: {
            query?: {
                cursor?: components["parameters"]["Cursor"];
                include_ended?: boolean;
                limit?: components["parameters"]["Limit"];
            };
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 창 목록 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["MaintenanceWindowListResponse"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
        };
    };
    createMaintenanceWindow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["MaintenanceWindowSpec"];
            };
        };
        responses: {
            /** @description 만든 창 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["MaintenanceWindow"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    getMaintenanceWindow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                windowId: components["parameters"]["MaintenanceWindowId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 창 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["MaintenanceWindow"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
        };
    };
    updateMaintenanceWindow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                windowId: components["parameters"]["MaintenanceWindowId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["MaintenanceWindowSpec"];
            };
        };
        responses: {
            /** @description 고친 창 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["MaintenanceWindow"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    deleteMaintenanceWindow: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                windowId: components["parameters"]["MaintenanceWindowId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 지웠다 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
        };
    };
    listNotificationChannels: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 채널 목록 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["NotificationChannelListResponse"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
        };
    };
    createNotificationChannel: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["NotificationChannelSpec"];
            };
        };
        responses: {
            /** @description 만든 채널 */
            201: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["NotificationChannel"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            409: components["responses"]["Conflict"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    getNotificationChannel: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                channelId: components["parameters"]["ChannelId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 채널 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["NotificationChannel"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
        };
    };
    updateNotificationChannel: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                channelId: components["parameters"]["ChannelId"];
            };
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["NotificationChannelSpec"];
            };
        };
        responses: {
            /** @description 고친 채널 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["NotificationChannel"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
            422: components["responses"]["UnprocessableEntity"];
        };
    };
    deleteNotificationChannel: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                channelId: components["parameters"]["ChannelId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 지웠다 */
            204: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            409: components["responses"]["Conflict"];
        };
    };
    testNotificationChannel: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path: {
                channelId: components["parameters"]["ChannelId"];
            };
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 시험 결과(성공·실패 모두 200) */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["ChannelTestResult"];
                };
            };
            401: components["responses"]["Unauthorized"];
            403: components["responses"]["Forbidden"];
            404: components["responses"]["NotFound"];
            429: components["responses"]["TooManyRequests"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    postRealtimeFirings: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["FiringBatch"];
            };
        };
        responses: {
            /** @description 저장했다. 발동마다 결과 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["FiringBatchResult"];
                };
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            413: components["responses"]["PayloadTooLarge"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getRealtimeRuleSnapshot: {
        parameters: {
            query?: {
                instance?: string;
                since?: number;
                wait?: number;
            };
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 실시간 룰 스냅샷 */
            200: {
                headers: {
                    /** @description `"<revision>"` */
                    ETag?: string;
                    "X-Rule-Revision-Reset"?: boolean;
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RealtimeRuleSnapshot"];
                };
            };
            /** @description `wait`초 안에 바뀐 것이 없다 */
            304: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
            400: components["responses"]["BadRequest"];
            401: components["responses"]["Unauthorized"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    getRealtimeRuleState: {
        parameters: {
            query?: never;
            header?: {
                /** @description 요청 추적 ID (ADR-0008). 감사로그와 연결된다. */
                "X-Request-Id"?: components["parameters"]["RequestId"];
            };
            path?: never;
            cookie?: never;
        };
        requestBody?: never;
        responses: {
            /** @description 룰 상태 */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content: {
                    "application/json": components["schemas"]["RealtimeRuleState"];
                };
            };
            401: components["responses"]["Unauthorized"];
            503: components["responses"]["ServiceUnavailable"];
        };
    };
    alertNotificationWebhook: {
        parameters: {
            query?: never;
            header: {
                "X-Webhook-Id": string;
                "X-Webhook-Signature": string;
                "X-Webhook-Timestamp": string;
            };
            path?: never;
            cookie?: never;
        };
        requestBody: {
            content: {
                "application/json": components["schemas"]["AlertNotification"];
            };
        };
        responses: {
            /** @description 받았다(2xx 아무것이나) */
            200: {
                headers: {
                    [name: string]: unknown;
                };
                content?: never;
            };
        };
    };
}
