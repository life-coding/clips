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
    "id": "q24-ends-with",
    "kind": "search",
    "file": "spec/ir/examples/search/q24-ends-with.json",
    "comment": "S15 끝 일치(I3 검색 종류 suffix) — 공격명이 RCE로 끝나는 위협 로그. 글자를 해석하지 않는다(README §3.7, 3.5). 대소문자 무시(기본)",
    "querySetId": "Q24",
    "ir": {
      "$comment": "S15 끝 일치(I3 검색 종류 suffix) — 공격명이 RCE로 끝나는 위협 로그. 글자를 해석하지 않는다(README §3.7, 3.5). 대소문자 무시(기본)",
      "version": "v0",
      "time_range": {
        "from": "2026-12-08T00:00:00Z",
        "to": "2026-12-09T00:00:00Z"
      },
      "filter": {
        "op": "and",
        "nodes": [
          {
            "op": "eq",
            "field": "category",
            "value": {
              "type": "string",
              "value": "threat"
            }
          },
          {
            "op": "ends_with",
            "field": "signature",
            "value": "RCE"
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
    "id": "q25-wildcard",
    "kind": "search",
    "file": "spec/ir/examples/search/q25-wildcard.json",
    "comment": "S15 와일드카드(I3 wildcard) — 공격명이 EXPLOIT로 시작해 어딘가에 SMB가 든 것. 값 전체에 맞춘다(앞뒤 고정, 3.43) — 그래서 끝에 *. 글자 그대로의 별표는 \\* (3.44)",
    "querySetId": "Q25",
    "ir": {
      "$comment": "S15 와일드카드(I3 wildcard) — 공격명이 EXPLOIT로 시작해 어딘가에 SMB가 든 것. 값 전체에 맞춘다(앞뒤 고정, 3.43) — 그래서 끝에 *. 글자 그대로의 별표는 \\* (3.44)",
      "version": "v0",
      "time_range": {
        "from": "2026-12-08T00:00:00Z",
        "to": "2026-12-09T00:00:00Z"
      },
      "filter": {
        "op": "wildcard",
        "field": "signature",
        "pattern": "EXPLOIT*SMB*"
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
    "id": "q26-regex",
    "kind": "search",
    "file": "spec/ir/examples/search/q26-regex.json",
    "comment": "S15 정규식(I3 regex) — 'ET SCAN …'·'ET POLICY …' 공격명. 부분 문법(3.45): 앞뒤 고정이라 ^·$ 없이, 끝의 .*로 나머지. 대소문자 구분",
    "querySetId": "Q26",
    "ir": {
      "$comment": "S15 정규식(I3 regex) — 'ET SCAN …'·'ET POLICY …' 공격명. 부분 문법(3.45): 앞뒤 고정이라 ^·$ 없이, 끝의 .*로 나머지. 대소문자 구분",
      "version": "v0",
      "time_range": {
        "from": "2026-12-08T00:00:00Z",
        "to": "2026-12-09T00:00:00Z"
      },
      "filter": {
        "op": "regex",
        "field": "signature",
        "pattern": "ET (SCAN|POLICY) .*",
        "case_sensitive": true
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
  },
  {
    "id": "q19-entities-new-sources",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q19-entities-new-sources.json",
    "comment": "S12 NW4 — 이 기간(2026-12-08)에 처음 본 위협 출발지 IP. 원천 entities(개체 단위 행, README §3.4): 장비를 가로질러 min(entity_first_seen)을 구해 늦은 순으로 받고, 기간 시작 이후인 행만 남기는 것은 받은 쪽(화면 within_range)이 한다 — 필터에 entity_first_seen ≥ from을 넣으면 다른 장비가 먼저 본 IP도 '처음'이 된다(필터는 장비별 행에 걸린다). 기간 끝 이전의 보관된 모든 날(기본 90일)에서 처음이므로 원본 30일을 훑지 않는다. 기준 구현·ClickHouse가 실행한다(H18이 pending/에서 옮김)",
    "querySetId": "Q19",
    "ir": {
      "$comment": "S12 NW4 — 이 기간(2026-12-08)에 처음 본 위협 출발지 IP. 원천 entities(개체 단위 행, README §3.4): 장비를 가로질러 min(entity_first_seen)을 구해 늦은 순으로 받고, 기간 시작 이후인 행만 남기는 것은 받은 쪽(화면 within_range)이 한다 — 필터에 entity_first_seen ≥ from을 넣으면 다른 장비가 먼저 본 IP도 '처음'이 된다(필터는 장비별 행에 걸린다). 기간 끝 이전의 보관된 모든 날(기본 90일)에서 처음이므로 원본 30일을 훑지 않는다. 기준 구현·ClickHouse가 실행한다(H18이 pending/에서 옮김)",
      "version": "v0",
      "source": "entities",
      "time_range": {
        "from": "2026-12-08T00:00:00Z",
        "to": "2026-12-09T00:00:00Z"
      },
      "filter": {
        "op": "and",
        "nodes": [
          {
            "op": "eq",
            "field": "entity_kind",
            "value": {
              "type": "string",
              "value": "src_ip"
            }
          },
          {
            "op": "eq",
            "field": "category",
            "value": {
              "type": "string",
              "value": "threat"
            }
          }
        ]
      },
      "aggregation": {
        "kind": "group_by",
        "fields": [
          "entity_ip"
        ],
        "metrics": [
          {
            "op": "min",
            "field": "entity_first_seen",
            "alias": "first_seen"
          },
          {
            "op": "sum",
            "field": "entity_events"
          },
          {
            "op": "distinct_count",
            "field": "device_type",
            "alias": "device_types"
          }
        ],
        "sort": [
          {
            "key": "first_seen",
            "order": "desc"
          }
        ],
        "limit": 100
      }
    }
  },
  {
    "id": "q20-slow-scan-having",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q20-slow-scan-having.json",
    "comment": "S13 BH1 느린 스캔 — 출발지마다 고유 목적지 포트를 세고, 집계 뒤 조건(having)으로 20개 이상인 출발지만 남긴 다음 고유 포트 많은 순 상위 100. 건수 순위와 무관하게 조건에 맞는 출발지가 모두 후보다(README §3.6). H19가 실행한다(pending/에서 옮김)",
    "querySetId": "Q20",
    "ir": {
      "$comment": "S13 BH1 느린 스캔 — 출발지마다 고유 목적지 포트를 세고, 집계 뒤 조건(having)으로 20개 이상인 출발지만 남긴 다음 고유 포트 많은 순 상위 100. 건수 순위와 무관하게 조건에 맞는 출발지가 모두 후보다(README §3.6). H19가 실행한다(pending/에서 옮김)",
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
          "value": "traffic"
        }
      },
      "aggregation": {
        "kind": "group_by",
        "fields": [
          "src_ip"
        ],
        "metrics": [
          {
            "op": "distinct_count",
            "field": "dst_port",
            "alias": "ports",
            "approximate": false
          },
          {
            "op": "distinct_count",
            "field": "dst_ip",
            "alias": "targets"
          },
          {
            "op": "count"
          }
        ],
        "having": [
          {
            "key": "ports",
            "op": "gte",
            "value": {
              "type": "int64",
              "value": 20
            }
          }
        ],
        "sort": [
          {
            "key": "ports",
            "order": "desc"
          }
        ],
        "limit": 100
      }
    }
  },
  {
    "id": "q21-attacks-daily-starts",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q21-attacks-daily-starts.json",
    "comment": "S13 DL6 — 날마다 시작한 공격 수와 그 공격들의 최고 속도(존별). 원천 attacks의 time_series는 공격 시작 시각(attack_started_at)이 든 버킷 하나에만 공격을 넣는다 — 버킷 합 = 기간에 시작한 공격 수(README §3.3 '시계열'). H19가 실행한다(pending/에서 옮김)",
    "querySetId": "Q21",
    "ir": {
      "$comment": "S13 DL6 — 날마다 시작한 공격 수와 그 공격들의 최고 속도(존별). 원천 attacks의 time_series는 공격 시작 시각(attack_started_at)이 든 버킷 하나에만 공격을 넣는다 — 버킷 합 = 기간에 시작한 공격 수(README §3.3 '시계열'). H19가 실행한다(pending/에서 옮김)",
      "version": "v0",
      "source": "attacks",
      "time_range": {
        "from": "2026-11-09T00:00:00Z",
        "to": "2026-12-09T00:00:00Z"
      },
      "aggregation": {
        "kind": "time_series",
        "interval": "1d",
        "metrics": [
          {
            "op": "count"
          },
          {
            "op": "max",
            "field": "attack_peak_rate",
            "alias": "peak_rate"
          }
        ],
        "group_by": [
          "zone"
        ],
        "limit": 20
      }
    }
  },
  {
    "id": "q22-entities-first-seen-having",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q22-entities-first-seen-having.json",
    "comment": "S13 NW4 — 장비를 가로질러 이 기간(2026-12-08)에 처음 본 위협 출발지 IP를 엔진에서 고른다: min(entity_first_seen) ≥ 기간 시작(having). q19는 받은 쪽(within_range)이 골라 limit에 잘릴 수 있었다(README §3.4·§3.6). H19가 실행한다(pending/에서 옮김)",
    "querySetId": "Q22",
    "ir": {
      "$comment": "S13 NW4 — 장비를 가로질러 이 기간(2026-12-08)에 처음 본 위협 출발지 IP를 엔진에서 고른다: min(entity_first_seen) ≥ 기간 시작(having). q19는 받은 쪽(within_range)이 골라 limit에 잘릴 수 있었다(README §3.4·§3.6). H19가 실행한다(pending/에서 옮김)",
      "version": "v0",
      "source": "entities",
      "time_range": {
        "from": "2026-12-08T00:00:00Z",
        "to": "2026-12-09T00:00:00Z"
      },
      "filter": {
        "op": "and",
        "nodes": [
          {
            "op": "eq",
            "field": "entity_kind",
            "value": {
              "type": "string",
              "value": "src_ip"
            }
          },
          {
            "op": "eq",
            "field": "category",
            "value": {
              "type": "string",
              "value": "threat"
            }
          }
        ]
      },
      "aggregation": {
        "kind": "group_by",
        "fields": [
          "entity_ip"
        ],
        "metrics": [
          {
            "op": "min",
            "field": "entity_first_seen",
            "alias": "first_seen"
          },
          {
            "op": "sum",
            "field": "entity_events"
          }
        ],
        "having": [
          {
            "key": "first_seen",
            "op": "gte",
            "value": {
              "type": "timestamp",
              "value": "2026-12-08T00:00:00Z"
            }
          }
        ],
        "sort": [
          {
            "key": "first_seen",
            "order": "desc"
          }
        ],
        "limit": 100
      }
    }
  },
  {
    "id": "q23-percentile-session-bytes",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q23-percentile-session-bytes.json",
    "comment": "S13 — 앱별 세션 바이트의 가운데값·p95·p99(근사, 순위 오차 ≤ max(1%, 1/n)). 평균은 큰 전송 몇 개에 끌려가므로 백분위로 '보통'과 '나쁠 때'를 본다(README §3.5). 롤업 상태로 합칠 수 없어 원본에서 답한다(3.34). H19가 실행한다(pending/에서 옮김)",
    "querySetId": "Q23",
    "ir": {
      "$comment": "S13 — 앱별 세션 바이트의 가운데값·p95·p99(근사, 순위 오차 ≤ max(1%, 1/n)). 평균은 큰 전송 몇 개에 끌려가므로 백분위로 '보통'과 '나쁠 때'를 본다(README §3.5). 롤업 상태로 합칠 수 없어 원본에서 답한다(3.34). H19가 실행한다(pending/에서 옮김)",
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
          "value": "traffic"
        }
      },
      "aggregation": {
        "kind": "group_by",
        "fields": [
          "app"
        ],
        "metrics": [
          {
            "op": "percentile",
            "field": "bytes",
            "p": 50
          },
          {
            "op": "percentile",
            "field": "bytes",
            "p": 95
          },
          {
            "op": "percentile",
            "field": "bytes",
            "p": 99,
            "approximate": false
          },
          {
            "op": "count"
          }
        ],
        "sort": [
          {
            "key": "p95_bytes",
            "order": "desc"
          }
        ],
        "limit": 20
      }
    }
  },
  {
    "id": "q27-regex-top-n",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q27-regex-top-n.json",
    "comment": "S15 정규식 + 집계 — 'Trojan/…'·'Win32/…' 꼴 악성코드 공격명(예: Trojan/Win32.SmartFortress2012)을 낸 출발지 상위 10. 값 전체가 맞아야 한다(3.43). 클래스 안의 점은 글자, 빼기는 \\-로 이스케이프(3.45). 슬래시는 메타가 아니다",
    "querySetId": "Q27",
    "ir": {
      "$comment": "S15 정규식 + 집계 — 'Trojan/…'·'Win32/…' 꼴 악성코드 공격명(예: Trojan/Win32.SmartFortress2012)을 낸 출발지 상위 10. 값 전체가 맞아야 한다(3.43). 클래스 안의 점은 글자, 빼기는 \\-로 이스케이프(3.45). 슬래시는 메타가 아니다",
      "version": "v0",
      "time_range": {
        "from": "2026-12-08T00:00:00Z",
        "to": "2026-12-09T00:00:00Z"
      },
      "filter": {
        "op": "regex",
        "field": "signature",
        "pattern": "(Trojan|Win32)/[A-Za-z0-9_.\\-]+"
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
    "id": "q29-daily-blocked-local-days",
    "kind": "stats",
    "file": "spec/ir/examples/stats/q29-daily-blocked-local-days.json",
    "comment": "FX12 시계열 시간대 — 보고서의 주간 일별 차단 건수. 기간은 Asia/Seoul 달력 한 주([12-20 00:00, 12-27 00:00) KST)이고, 버킷이 그 시간대 자정(15:00Z)에서 시작한다(README §3.8 3.8a). time_zone이 없으면 버킷이 00:00Z(09:00 KST)에서 잘려 양 끝 막대가 반쪽이 된다",
    "querySetId": "Q29",
    "ir": {
      "$comment": "FX12 시계열 시간대 — 보고서의 주간 일별 차단 건수. 기간은 Asia/Seoul 달력 한 주([12-20 00:00, 12-27 00:00) KST)이고, 버킷이 그 시간대 자정(15:00Z)에서 시작한다(README §3.8 3.8a). time_zone이 없으면 버킷이 00:00Z(09:00 KST)에서 잘려 양 끝 막대가 반쪽이 된다",
      "version": "v0",
      "time_range": {
        "from": "2026-12-19T15:00:00Z",
        "to": "2026-12-26T15:00:00Z"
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
        "time_zone": "Asia/Seoul",
        "metrics": [
          {
            "op": "count"
          }
        ]
      }
    }
  }
] as const;
