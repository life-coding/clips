/**
 * `spec/openapi/*.yaml`의 스키마로 목 응답을 검증한다.
 *
 * 왜 필요한가: 목이 명세를 벗어나면 화면도 같이 벗어나고, 실제 서버에 붙이는 날 터진다.
 * 그래서 목의 응답을 **명세 원본**으로 검증한다. 타입 검사만으로는 `additionalProperties`,
 * `pattern`, `minimum` 같은 제약이 잡히지 않는다.
 *
 * OpenAPI 3.1의 스키마는 JSON Schema 2020-12다. 그래서 ajv(2020)로 그대로 컴파일한다.
 */
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import Ajv2020, { type ValidateFunction } from 'ajv/dist/2020.js';
import addFormats from 'ajv-formats';
import { parse as parseYaml } from 'yaml';

const here = dirname(fileURLToPath(import.meta.url));
const SPEC_DIR = resolve(here, '../../../spec/openapi');

export const SPEC_FILES = [
  'common.yaml',
  'data-query.yaml',
  'ops-metrics.yaml',
  'log-onboarding.yaml',
  'device-registry.yaml',
  'ingest-config.yaml',
  'content.yaml',
  'alerting.yaml',
  'access.yaml',
] as const;
export type SpecFile = (typeof SPEC_FILES)[number];

/**
 * 명세의 알려진 결함.
 *
 * `allOf`로 조합한 스키마의 **기반 쪽**에 `additionalProperties: false`가 걸려 있으면
 * JSON Schema에서는 그 스키마를 만족하는 값이 존재할 수 없다. `allOf`의 각 가지는 독립적으로
 * 검증되므로, 파생 쪽이 더한 속성이 기반 쪽의 `additionalProperties: false`에 걸린다.
 *
 * - `data-query.yaml` `StatsMeta` = `allOf[SearchMeta(additionalProperties:false), {from_rollup, rollup_interval}]`
 * - `ops-metrics.yaml` `Listener`  = `allOf[ListenerSpec(additionalProperties:false), {id, status, ...}]`
 *
 * 두 스키마의 **의도**는 설명에 분명히 적혀 있다("SearchMeta에 롤업 사용 여부를 더한 것",
 * "ListenerSpec + id·status"). 그래서 콘솔은 의도대로 구현하고, 검증할 때만 기반 쪽의
 * `additionalProperties`를 푼다. F4에 수정을 제안했다 (web/README.md "명세에 제안할 것").
 *
 * TODO(J1): F4가 `unevaluatedProperties`로 고치면 이 목록을 지운다.
 */
const ALLOF_BASE_SCHEMAS: readonly { file: SpecFile; schema: string }[] = [
  { file: 'data-query.yaml', schema: 'SearchMeta' },
  { file: 'ops-metrics.yaml', schema: 'ListenerSpec' },
];

/**
 * 명세 사이의 어긋남(J14 발견, spec PR로 고칠 것): content.yaml `DeviceStatusWidgetSource.query.limit`은 `maximum: 100`인데
 * spec/content/widget.schema.json `DeviceStatusSource.limit`과 README §4.13은 1~1000이고 콘텐츠(`dashboard.disconnected_count`)가 1000을 쓴다.
 * 목은 콘텐츠 값을 그대로 주므로 검증할 때만 이 상한을 푼다.
 * TODO(J14): spec에서 content.yaml을 1000으로 맞추면 이 목록을 지운다.
 */
const RELAXED_MAXIMUM: readonly { file: SpecFile; path: readonly string[] }[] = [
  { file: 'content.yaml', path: ['DeviceStatusWidgetSource', 'properties', 'query', 'properties', 'limit'] },
];

/**
 * 명세에 **곧 더해질** 칸(lead 결정, 아직 spec PR 전). 목·화면이 먼저 쓰고, 검증할 때만 그 칸을 명세에 넣어 본다.
 *
 * - `alerting.yaml` `AlertFields.fire_count`: 이 알람으로 묶인 발동 횟수(CF-D12 "묶인 건수", AL-K2). H33 spec PR이 더한다(J31, 2026-12-22).
 *
 * TODO(H33): spec PR이 머지되면 이 목록을 지운다(명세에 이미 있으면 아래에서 멈춘다 — 낡은 목록을 알린다).
 */
const PENDING_PROPERTIES: readonly { file: SpecFile; schema: string; property: string; definition: Record<string, unknown> }[] = [
  {
    file: 'alerting.yaml',
    schema: 'AlertFields',
    property: 'fire_count',
    definition: { type: 'integer', format: 'int64', minimum: 0 },
  },
];

interface SpecDocument {
  readonly components?: {
    readonly schemas?: Record<string, unknown>;
  };
}

function loadSpec(file: SpecFile): SpecDocument {
  return parseYaml(readFileSync(resolve(SPEC_DIR, file), 'utf8')) as SpecDocument;
}

/**
 * `$ref`의 `common.yaml#/...` 같은 파일 간 참조를 ajv가 풀 수 있게 `$id`를 붙인다.
 * 상대 경로가 그대로 `$id`가 되므로 참조 문자열을 고치지 않아도 된다.
 */
function withSchemaId(document: SpecDocument, file: SpecFile): Record<string, unknown> {
  return { $id: file, ...(document as Record<string, unknown>) };
}

function relaxAllOfBase(documents: Map<SpecFile, Record<string, unknown>>): void {
  for (const { file, schema } of ALLOF_BASE_SCHEMAS) {
    const document = documents.get(file);
    const components = document?.['components'] as
      | { schemas?: Record<string, Record<string, unknown>> }
      | undefined;
    const target = components?.schemas?.[schema];
    if (target === undefined) {
      throw new Error(
        `명세 결함 목록이 낡았다: ${file}의 ${schema}가 없다. spec-schemas.ts를 갱신해라.`,
      );
    }
    delete target['additionalProperties'];
  }
}

export interface SpecValidators {
  /** 스키마 이름으로 검증 함수를 꺼낸다. 없으면 던진다. */
  readonly validator: (file: SpecFile, schema: string) => ValidateFunction;
  /** 마지막 검증의 오류를 사람이 읽을 한 줄로. */
  readonly explain: (validate: ValidateFunction) => string;
}

export function buildSpecValidators(): SpecValidators {
  const ajv = new Ajv2020({
    strict: false,
    allErrors: true,
    // OpenAPI 전용 키워드. 스키마 검증에는 영향이 없다.
    keywords: ['x-json-schema', 'example', 'summary', 'discriminator'],
    validateFormats: true,
  });
  addFormats(ajv);

  const documents = new Map<SpecFile, Record<string, unknown>>();
  for (const file of SPEC_FILES) {
    documents.set(file, withSchemaId(loadSpec(file), file));
  }
  relaxAllOfBase(documents);
  for (const { file, schema, property, definition } of PENDING_PROPERTIES) {
    const target = (documents.get(file)?.['components'] as { schemas?: Record<string, { properties?: Record<string, unknown> }> } | undefined)?.schemas?.[schema];
    if (target?.properties === undefined) throw new Error(`명세 결함 목록이 낡았다: ${file} ${schema}`);
    if (property in target.properties) throw new Error(`${file} ${schema}.${property}가 이제 명세에 있다 — PENDING_PROPERTIES에서 지워라(H33).`);
    target.properties[property] = definition;
  }
  for (const { file, path } of RELAXED_MAXIMUM) {
    let node = (documents.get(file)?.['components'] as { schemas?: Record<string, unknown> } | undefined)?.schemas as Record<string, unknown> | undefined;
    for (const key of path) node = node?.[key] as Record<string, unknown> | undefined;
    if (node === undefined || !('maximum' in node)) throw new Error(`명세 결함 목록이 낡았다: ${file} ${path.join('.')}`);
    delete node['maximum'];
  }
  for (const [file, document] of documents) {
    ajv.addSchema(document, file);
  }

  const cache = new Map<string, ValidateFunction>();

  return {
    validator: (file, schema) => {
      const key = `${file}#/components/schemas/${schema}`;
      const cached = cache.get(key);
      if (cached) return cached;
      const compiled = ajv.getSchema(key);
      if (!compiled) throw new Error(`명세에 그 스키마가 없다: ${key}`);
      cache.set(key, compiled as ValidateFunction);
      return compiled as ValidateFunction;
    },
    explain: (validate) =>
      (validate.errors ?? [])
        .map((error) => `${error.instancePath || '/'} ${error.message ?? ''}`)
        .join('; '),
  };
}
