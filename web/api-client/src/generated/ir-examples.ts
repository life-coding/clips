/* eslint-disable */
/**
 * 생성물. 손으로 고치지 않는다.
 * 원본: spec/ir/examples (search, stats)
 * 다시 만들기: pnpm --filter @web/api-client run generate
 */

/** 질의 종류. `search`는 query.schema.json, `stats`는 aggregation.schema.json이다. */
export type IrExampleKind = 'search' | 'stats';

export interface IrExample {
  /** 파일 이름에서 온 식별자 (예: `q07-top-n-src-ip`). */
  readonly id: string;
  readonly kind: IrExampleKind;
  /** 원본 파일 경로. 화면에 출처로 보여준다. */
  readonly file: string;
  /** 예제의 `$comment`. 사람이 읽는 설명이다. */
  readonly comment: string;
  /** docs/architecture.md §13.1의 쿼리 세트 ID (Q1~Q12). */
  readonly querySetId: string;
  /** 예제 IR 본문 그대로. */
  readonly ir: Readonly<Record<string, unknown>>;
}

export const IR_EXAMPLES: readonly IrExample[] = [
  {
    "id": "q01-recent-logs-page2",
    "kind": "search",
    "file": "spec/ir/examples/search/q01-recent-logs-page2.json",
    "comment": "Q1 페이지 이동 — 같은 질의에 앞 응답의 next_cursor를 붙인다. 커서는 불투명 문자열이다",
    "querySetId": "Q1",
    "ir": {
      "$comment": "Q1 페이지 이동 — 같은 질의에 앞 응답의 next_cursor를 붙인다. 커서는 불투명 문자열이다",
      "version": "v0",
      "time_range": {
        "field": "event_time",
        "from": "2026-11-30T23:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "sort": [
        {
          "field": "event_time",
          "order": "desc"
        }
      ],
      "page": {
        "cursor": "eyJleGFtcGxlIjoib3BhcXVlLWN1cnNvci12YWx1ZSJ9"
      },
      "limit": 100
    }
  },
  {
    "id": "q01-recent-logs",
    "kind": "search",
    "file": "spec/ir/examples/search/q01-recent-logs.json",
    "comment": "Q1 최근 로그 목록 — 최근 1시간, 최신순 100건 (docs/architecture.md §13.1)",
    "querySetId": "Q1",
    "ir": {
      "$comment": "Q1 최근 로그 목록 — 최근 1시간, 최신순 100건 (docs/architecture.md §13.1)",
      "version": "v0",
      "time_range": {
        "field": "event_time",
        "from": "2026-11-30T23:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "sort": [
        {
          "field": "event_time",
          "order": "desc"
        }
      ],
      "limit": 100
    }
  },
  {
    "id": "q02-field-match",
    "kind": "search",
    "file": "spec/ir/examples/search/q02-field-match.json",
    "comment": "Q2 필드 일치 — 24시간, action = deny AND dst_port = 445",
    "querySetId": "Q2",
    "ir": {
      "$comment": "Q2 필드 일치 — 24시간, action = deny AND dst_port = 445",
      "version": "v0",
      "time_range": {
        "from": "2026-11-30T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "filter": {
        "op": "and",
        "nodes": [
          {
            "op": "eq",
            "field": "action",
            "value": {
              "type": "string",
              "value": "deny"
            }
          },
          {
            "op": "eq",
            "field": "dst_port",
            "value": {
              "type": "int64",
              "value": 445
            }
          }
        ]
      },
      "sort": [
        {
          "field": "event_time",
          "order": "desc"
        }
      ],
      "limit": 100
    }
  },
  {
    "id": "q03-ip-history",
    "kind": "search",
    "file": "spec/ir/examples/search/q03-ip-history.json",
    "comment": "Q3 특정 IP 장기 이력 — 출발지 또는 목적지가 그 IP인 로그, 30일",
    "querySetId": "Q3",
    "ir": {
      "$comment": "Q3 특정 IP 장기 이력 — 출발지 또는 목적지가 그 IP인 로그, 30일",
      "version": "v0",
      "time_range": {
        "from": "2026-11-01T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "filter": {
        "op": "or",
        "nodes": [
          {
            "op": "eq",
            "field": "src_ip",
            "value": {
              "type": "ip",
              "value": "203.0.113.45"
            }
          },
          {
            "op": "eq",
            "field": "dst_ip",
            "value": {
              "type": "ip",
              "value": "203.0.113.45"
            }
          }
        ]
      },
      "sort": [
        {
          "field": "event_time",
          "order": "desc"
        }
      ],
      "limit": 200
    }
  },
  {
    "id": "q04-partial-match",
    "kind": "search",
    "file": "spec/ir/examples/search/q04-partial-match.json",
    "comment": "Q4 부분 일치 — URL에 login 포함, 7일. url은 A1 확정 전 필드다 (README.md §6)",
    "querySetId": "Q4",
    "ir": {
      "$comment": "Q4 부분 일치 — URL에 login 포함, 7일. url은 A1 확정 전 필드다 (README.md §6)",
      "version": "v0",
      "time_range": {
        "from": "2026-11-24T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "filter": {
        "op": "contains",
        "field": "url",
        "value": "login",
        "case_sensitive": false
      },
      "sort": [
        {
          "field": "event_time",
          "order": "desc"
        }
      ],
      "limit": 100
    }
  },
  {
    "id": "q05-composite",
    "kind": "search",
    "file": "spec/ir/examples/search/q05-composite.json",
    "comment": "Q5 복합 조건 — 장비 + 정책 + 국가 + 시간. severity 범위와 필드 존재까지 섞는다",
    "querySetId": "Q5",
    "ir": {
      "$comment": "Q5 복합 조건 — 장비 + 정책 + 국가 + 시간. severity 범위와 필드 존재까지 섞는다",
      "version": "v0",
      "time_range": {
        "from": "2026-11-28T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "filter": {
        "op": "and",
        "nodes": [
          {
            "op": "in",
            "field": "device_id",
            "values": [
              {
                "type": "int64",
                "value": 11
              },
              {
                "type": "int64",
                "value": 12
              },
              {
                "type": "int64",
                "value": 13
              }
            ]
          },
          {
            "op": "eq",
            "field": "policy",
            "value": {
              "type": "string",
              "value": "wan-to-dmz"
            }
          },
          {
            "op": "eq",
            "field": "src_country",
            "value": {
              "type": "country",
              "value": "CN"
            }
          },
          {
            "op": "range",
            "field": "severity",
            "from": {
              "type": "int64",
              "value": 4
            }
          },
          {
            "op": "exists",
            "field": "user"
          },
          {
            "op": "not",
            "node": {
              "op": "eq",
              "field": "action",
              "value": {
                "type": "string",
                "value": "allow"
              }
            }
          }
        ]
      },
      "sort": [
        {
          "field": "severity",
          "order": "desc"
        },
        {
          "field": "event_time",
          "order": "desc"
        }
      ],
      "limit": 100
    }
  },
  {
    "id": "q06-export",
    "kind": "search",
    "file": "spec/ir/examples/search/q06-export.json",
    "comment": "Q6 대량 내보내기 — 1일 조건 결과 10만 건. fields로 투영해 전송량을 줄인다. 내보내기 포맷은 범위 밖",
    "querySetId": "Q6",
    "ir": {
      "$comment": "Q6 대량 내보내기 — 1일 조건 결과 10만 건. fields로 투영해 전송량을 줄인다. 내보내기 포맷은 범위 밖",
      "version": "v0",
      "time_range": {
        "from": "2026-11-30T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "filter": {
        "op": "eq",
        "field": "category",
        "value": {
          "type": "string",
          "value": "traffic"
        }
      },
      "sort": [
        {
          "field": "event_time",
          "order": "asc"
        }
      ],
      "fields": [
        "event_time",
        "device_id",
        "action",
        "src_ip",
        "src_port",
        "dst_ip",
        "dst_port",
        "proto",
        "bytes",
        "pkts"
      ],
      "limit": 100000
    }
  },
  {
    "id": "q12-session-trace",
    "kind": "search",
    "file": "spec/ir/examples/search/q12-session-trace.json",
    "comment": "Q12 세션 추적 — session_id로 여러 장비 로그를 모아 시간순으로 본다. session_id는 A1 확정 전 필드다 (README.md §6)",
    "querySetId": "Q12",
    "ir": {
      "$comment": "Q12 세션 추적 — session_id로 여러 장비 로그를 모아 시간순으로 본다. session_id는 A1 확정 전 필드다 (README.md §6)",
      "version": "v0",
      "time_range": {
        "from": "2026-11-30T12:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "filter": {
        "op": "eq",
        "field": "session_id",
        "value": {
          "type": "string",
          "value": "0f3a9c21-7b64-4e88-9a0d-5c1e2f7b8a44"
        }
      },
      "sort": [
        {
          "field": "event_time",
          "order": "asc"
        }
      ],
      "limit": 500
    }
  },
  {
    "id": "q18-attacks-open-list",
    "kind": "search",
    "file": "spec/ir/examples/search/q18-attacks-open-list.json",
    "comment": "SC M-DD2 진행 중 공격 표·D12 띠 (S8) — 공격 단위 행 검색. attack_state = open을 원천 조건으로 걸므로 화면 거르기(row_filter phases = 1)가 필요 없고 limit에 잘린 행 문제도 없다. 행의 fields에는 attack_started_at·attack_last_seen이 늘 들어 있다(README §3.3). A-DD1 머리 카드는 같은 모양에 attack_id eq, limit 1",
    "querySetId": "Q18",
    "ir": {
      "$comment": "SC M-DD2 진행 중 공격 표·D12 띠 (S8) — 공격 단위 행 검색. attack_state = open을 원천 조건으로 걸므로 화면 거르기(row_filter phases = 1)가 필요 없고 limit에 잘린 행 문제도 없다. 행의 fields에는 attack_started_at·attack_last_seen이 늘 들어 있다(README §3.3). A-DD1 머리 카드는 같은 모양에 attack_id eq, limit 1",
      "version": "v0",
      "source": "attacks",
      "time_range": {
        "from": "2026-12-08T10:00:00Z",
        "to": "2026-12-09T10:00:00Z"
      },
      "filter": {
        "op": "eq",
        "field": "attack_state",
        "value": {
          "type": "string",
          "value": "open"
        }
      },
      "sort": [
        {
          "field": "attack_started_at",
          "order": "desc"
        }
      ],
      "limit": 100,
      "fields": [
        "attack_id",
        "zone",
        "device_id",
        "attack_started_at",
        "attack_last_seen",
        "attack_peak_rate",
        "attack_phases",
        "attack_events"
      ]
    }
  },
  {
    "id": "q02-count",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q02-count.json",
    "comment": "Q2 보조 — 같은 조건의 총 건수. 검색 결과 위에 '총 N건'을 띄우는 데 쓴다",
    "querySetId": "Q2",
    "ir": {
      "$comment": "Q2 보조 — 같은 조건의 총 건수. 검색 결과 위에 '총 N건'을 띄우는 데 쓴다",
      "version": "v0",
      "time_range": {
        "from": "2026-11-30T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "filter": {
        "op": "and",
        "nodes": [
          {
            "op": "eq",
            "field": "action",
            "value": {
              "type": "string",
              "value": "deny"
            }
          },
          {
            "op": "eq",
            "field": "dst_port",
            "value": {
              "type": "int64",
              "value": 445
            }
          }
        ]
      },
      "aggregation": {
        "kind": "count"
      }
    }
  },
  {
    "id": "q07-top-n-signature",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q07-top-n-signature.json",
    "comment": "Q7 Top-N — 1일 공격명 Top 10 (threat 카테고리)",
    "querySetId": "Q7",
    "ir": {
      "$comment": "Q7 Top-N — 1일 공격명 Top 10 (threat 카테고리)",
      "version": "v0",
      "time_range": {
        "from": "2026-11-30T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "filter": {
        "op": "eq",
        "field": "category",
        "value": {
          "type": "string",
          "value": "threat"
        }
      },
      "aggregation": {
        "kind": "top_n",
        "field": "signature",
        "limit": 10
      }
    }
  },
  {
    "id": "q07-top-n-src-ip",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q07-top-n-src-ip.json",
    "comment": "Q7 Top-N — 1일 출발지 IP Top 10",
    "querySetId": "Q7",
    "ir": {
      "$comment": "Q7 Top-N — 1일 출발지 IP Top 10",
      "version": "v0",
      "time_range": {
        "from": "2026-11-30T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "aggregation": {
        "kind": "top_n",
        "field": "src_ip",
        "metric": {
          "op": "count",
          "alias": "events"
        },
        "order": "desc",
        "limit": 10
      }
    }
  },
  {
    "id": "q08-time-series-5m",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q08-time-series-5m.json",
    "comment": "Q8 시계열 — 1일 5분 단위 추이. 장비별로 계열을 나누고 상위 5개만 남긴다",
    "querySetId": "Q8",
    "ir": {
      "$comment": "Q8 시계열 — 1일 5분 단위 추이. 장비별로 계열을 나누고 상위 5개만 남긴다",
      "version": "v0",
      "time_range": {
        "from": "2026-11-30T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "aggregation": {
        "kind": "time_series",
        "interval": "5m",
        "metrics": [
          {
            "op": "count",
            "alias": "events"
          },
          {
            "op": "sum",
            "field": "bytes",
            "alias": "bytes_total"
          }
        ],
        "group_by": [
          "device_id"
        ],
        "limit": 5
      }
    }
  },
  {
    "id": "q08-time-series-daily",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q08-time-series-daily.json",
    "comment": "Q8 시계열 — 30일 일별 차단 건수",
    "querySetId": "Q8",
    "ir": {
      "$comment": "Q8 시계열 — 30일 일별 차단 건수",
      "version": "v0",
      "time_range": {
        "from": "2026-11-01T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "filter": {
        "op": "eq",
        "field": "action",
        "value": {
          "type": "string",
          "value": "deny"
        }
      },
      "aggregation": {
        "kind": "time_series",
        "interval": "1d",
        "metrics": [
          {
            "op": "count",
            "alias": "denied"
          }
        ]
      }
    }
  },
  {
    "id": "q09-group-by",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q09-group-by.json",
    "comment": "Q9 다차원 통계 — 국가 × 공격 유형 × 장비 (7일)",
    "querySetId": "Q9",
    "ir": {
      "$comment": "Q9 다차원 통계 — 국가 × 공격 유형 × 장비 (7일)",
      "version": "v0",
      "time_range": {
        "from": "2026-11-24T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "filter": {
        "op": "eq",
        "field": "category",
        "value": {
          "type": "string",
          "value": "threat"
        }
      },
      "aggregation": {
        "kind": "group_by",
        "fields": [
          "src_country",
          "signature",
          "device_id"
        ],
        "metrics": [
          {
            "op": "count",
            "alias": "events"
          },
          {
            "op": "distinct_count",
            "field": "src_ip",
            "alias": "unique_src",
            "approximate": true
          }
        ],
        "sort": [
          {
            "key": "events",
            "order": "desc"
          }
        ],
        "limit": 100
      }
    }
  },
  {
    "id": "q10-distinct-count",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q10-distinct-count.json",
    "comment": "Q10 고유값 개수 — 1일 고유 출발지 IP 수. 정확한 값이 필요하면 approximate를 false로 둔다(엔진이 거절할 수 있다)",
    "querySetId": "Q10",
    "ir": {
      "$comment": "Q10 고유값 개수 — 1일 고유 출발지 IP 수. 정확한 값이 필요하면 approximate를 false로 둔다(엔진이 거절할 수 있다)",
      "version": "v0",
      "time_range": {
        "from": "2026-11-30T00:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "aggregation": {
        "kind": "distinct_count",
        "field": "src_ip",
        "approximate": true
      }
    }
  },
  {
    "id": "q11-dashboard-widget",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q11-dashboard-widget.json",
    "comment": "Q11 대시보드 동시 부하 — 위젯 하나가 쓰는 질의. Q11은 이 질의와 Q7·Q8을 동시에 반복 실행하는 부하 시나리오다(bench, 흐름 I)",
    "querySetId": "Q11",
    "ir": {
      "$comment": "Q11 대시보드 동시 부하 — 위젯 하나가 쓰는 질의. Q11은 이 질의와 Q7·Q8을 동시에 반복 실행하는 부하 시나리오다(bench, 흐름 I)",
      "version": "v0",
      "time_range": {
        "field": "recv_time",
        "from": "2026-11-30T22:00:00Z",
        "to": "2026-12-01T00:00:00Z"
      },
      "aggregation": {
        "kind": "group_by",
        "fields": [
          "category",
          "action"
        ],
        "metrics": [
          {
            "op": "count",
            "alias": "events"
          }
        ],
        "sort": [
          {
            "key": "events",
            "order": "desc"
          },
          {
            "key": "category",
            "order": "asc"
          }
        ],
        "limit": 50
      }
    }
  },
  {
    "id": "q13-attack-timeline",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q13-attack-timeline.json",
    "comment": "SC M-DD1 공격 타임라인 (S7) — attack_id·zone별 처음·마지막 발생 시각과 최고 공격 속도. min·max(event_time)는 롤업에 없어 원본(ddos)에서 답한다(README §3.2 3.29). 지속 시간(끝 − 시작)은 화면이 뺀다(3.28)",
    "querySetId": "Q13",
    "ir": {
      "$comment": "SC M-DD1 공격 타임라인 (S7) — attack_id·zone별 처음·마지막 발생 시각과 최고 공격 속도. min·max(event_time)는 롤업에 없어 원본(ddos)에서 답한다(README §3.2 3.29). 지속 시간(끝 − 시작)은 화면이 뺀다(3.28)",
      "version": "v0",
      "time_range": {
        "from": "2026-12-08T00:00:00Z",
        "to": "2026-12-09T00:00:00Z"
      },
      "filter": {
        "op": "eq",
        "field": "category",
        "value": {
          "type": "string",
          "value": "ddos"
        }
      },
      "aggregation": {
        "kind": "group_by",
        "fields": [
          "attack_id",
          "zone"
        ],
        "metrics": [
          {
            "op": "min",
            "field": "event_time",
            "alias": "started_at"
          },
          {
            "op": "max",
            "field": "event_time",
            "alias": "last_seen"
          },
          {
            "op": "max",
            "field": "rate"
          }
        ],
        "sort": [
          {
            "key": "started_at",
            "order": "desc"
          }
        ],
        "limit": 500
      }
    }
  },
  {
    "id": "q14-counter-traffic",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q14-counter-traffic.json",
    "comment": "SC M-DD5 인바운드·아웃바운드 × 프로토콜 트래픽 (S7, S8에서 A11 규칙으로 맞춤) — 펼친 카운터 레코드(metrics, spec/journal/expand.md)를 1분 버킷으로 더한다. 장비 전체 = 장비가 보낸 합계 행(summary = true AND stat_ip_version = all, A11). 모듈 하나(bridgePort, module_id 3014)로 좁힌다 — physicalPort도 같은 칸 조합의 합계 행을 내서 모듈 조건이 없으면 두 모듈을 더한다(F11). 콘텐츠 위젯은 scope.module로 적고 server가 코드로 푼다. bps = sum_bytes × 8 ÷ 60 은 화면이 계산한다(README §3.2 3.27)",
    "querySetId": "Q14",
    "ir": {
      "$comment": "SC M-DD5 인바운드·아웃바운드 × 프로토콜 트래픽 (S7, S8에서 A11 규칙으로 맞춤) — 펼친 카운터 레코드(metrics, spec/journal/expand.md)를 1분 버킷으로 더한다. 장비 전체 = 장비가 보낸 합계 행(summary = true AND stat_ip_version = all, A11). 모듈 하나(bridgePort, module_id 3014)로 좁힌다 — physicalPort도 같은 칸 조합의 합계 행을 내서 모듈 조건이 없으면 두 모듈을 더한다(F11). 콘텐츠 위젯은 scope.module로 적고 server가 코드로 푼다. bps = sum_bytes × 8 ÷ 60 은 화면이 계산한다(README §3.2 3.27)",
      "version": "v0",
      "time_range": {
        "from": "2026-12-09T09:00:00Z",
        "to": "2026-12-09T10:00:00Z"
      },
      "filter": {
        "op": "and",
        "nodes": [
          {
            "op": "eq",
            "field": "category",
            "value": {
              "type": "string",
              "value": "metrics"
            }
          },
          {
            "op": "eq",
            "field": "module_id",
            "value": {
              "type": "int64",
              "value": 3014
            }
          },
          {
            "op": "eq",
            "field": "summary",
            "value": {
              "type": "bool",
              "value": true
            }
          },
          {
            "op": "eq",
            "field": "stat_ip_version",
            "value": {
              "type": "string",
              "value": "all"
            }
          },
          {
            "op": "in",
            "field": "outcome",
            "values": [
              {
                "type": "string",
                "value": "rx"
              }
            ]
          }
        ]
      },
      "aggregation": {
        "kind": "time_series",
        "interval": "1m",
        "group_by": [
          "stat_direction",
          "proto"
        ],
        "metrics": [
          {
            "op": "sum",
            "field": "bytes"
          },
          {
            "op": "sum",
            "field": "pkts"
          }
        ]
      }
    }
  },
  {
    "id": "q15-device-resource",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q15-device-resource.json",
    "comment": "SC M-DD9·M-FW8 장비 자원 (S7) — 장비별 1분 평균·최고 CPU 사용률. 사용률은 비율이라 더하지 않는다(avg·max). 롤업으로 답하려면 cpu_usage의 합·값 있는 수·최댓값 상태가 있어야 한다(README §3.2 3.29, F11)",
    "querySetId": "Q15",
    "ir": {
      "$comment": "SC M-DD9·M-FW8 장비 자원 (S7) — 장비별 1분 평균·최고 CPU 사용률. 사용률은 비율이라 더하지 않는다(avg·max). 롤업으로 답하려면 cpu_usage의 합·값 있는 수·최댓값 상태가 있어야 한다(README §3.2 3.29, F11)",
      "version": "v0",
      "time_range": {
        "from": "2026-12-09T09:00:00Z",
        "to": "2026-12-09T10:00:00Z"
      },
      "filter": {
        "op": "eq",
        "field": "category",
        "value": {
          "type": "string",
          "value": "metrics"
        }
      },
      "aggregation": {
        "kind": "time_series",
        "interval": "1m",
        "group_by": [
          "device_id"
        ],
        "metrics": [
          {
            "op": "avg",
            "field": "cpu_usage"
          },
          {
            "op": "max",
            "field": "cpu_usage"
          }
        ],
        "limit": 50
      }
    }
  },
  {
    "id": "q16-attacks-open-count",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q16-attacks-open-count.json",
    "comment": "SC D4 '진행 중 N' (S8) — 공격 단위 행(source attacks, README §3.3)에서 기간과 겹치는 진행 중 공격 수. 공격 하나가 행 하나라 count가 곧 공격 수다(distinct_count(attack_id)가 필요 없다). 기간 내 전체 M은 같은 질의에서 attack_state 조건을 뺀다",
    "querySetId": "Q16",
    "ir": {
      "$comment": "SC D4 '진행 중 N' (S8) — 공격 단위 행(source attacks, README §3.3)에서 기간과 겹치는 진행 중 공격 수. 공격 하나가 행 하나라 count가 곧 공격 수다(distinct_count(attack_id)가 필요 없다). 기간 내 전체 M은 같은 질의에서 attack_state 조건을 뺀다",
      "version": "v0",
      "source": "attacks",
      "time_range": {
        "from": "2026-12-08T10:00:00Z",
        "to": "2026-12-09T10:00:00Z"
      },
      "filter": {
        "op": "eq",
        "field": "attack_state",
        "value": {
          "type": "string",
          "value": "open"
        }
      },
      "aggregation": {
        "kind": "count"
      }
    }
  },
  {
    "id": "q17-attacks-by-zone",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q17-attacks-by-zone.json",
    "comment": "SC M-DD1 공격 타임라인·A-DD3 존별 공격 (S8) — 공격 단위 행을 존·공격·상태로 묶는다. 공격 하나가 행 하나라 min·max가 그 공격의 값 그대로다. 간트는 open_when {column: attack_state, equals: open}으로 진행 중을 연다. q13(원본에서 min·max(event_time))과 같은 질문을 원본 훑기 없이 답한다",
    "querySetId": "Q17",
    "ir": {
      "$comment": "SC M-DD1 공격 타임라인·A-DD3 존별 공격 (S8) — 공격 단위 행을 존·공격·상태로 묶는다. 공격 하나가 행 하나라 min·max가 그 공격의 값 그대로다. 간트는 open_when {column: attack_state, equals: open}으로 진행 중을 연다. q13(원본에서 min·max(event_time))과 같은 질문을 원본 훑기 없이 답한다",
      "version": "v0",
      "source": "attacks",
      "time_range": {
        "from": "2026-12-08T00:00:00Z",
        "to": "2026-12-09T00:00:00Z"
      },
      "aggregation": {
        "kind": "group_by",
        "fields": [
          "zone",
          "attack_id",
          "attack_state"
        ],
        "metrics": [
          {
            "op": "min",
            "field": "attack_started_at",
            "alias": "started_at"
          },
          {
            "op": "max",
            "field": "attack_last_seen",
            "alias": "last_seen"
          },
          {
            "op": "max",
            "field": "attack_peak_rate",
            "alias": "peak_rate"
          }
        ],
        "sort": [
          {
            "key": "started_at",
            "order": "desc"
          }
        ],
        "limit": 500
      }
    }
  }
] as const;
