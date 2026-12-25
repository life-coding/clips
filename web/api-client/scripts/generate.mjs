// spec/ -> src/generated/*.ts
//
// API 타입과 예제 질의는 손으로 쓰지 않는다 (J1 기술 스택, ADR-0008 명세 우선).
// 생성물은 커밋한다. 그래야 spec/ 변경이 web 쪽 diff로 드러난다.
import { mkdir, readdir, readFile, writeFile } from 'node:fs/promises';
import { basename, dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import openapiTS, { astToString } from 'openapi-typescript';

const here = dirname(fileURLToPath(import.meta.url));
const specRoot = resolve(here, '../../../spec');
const outDir = resolve(here, '../src/generated');

/** 블록 주석을 닫는 두 글자가 경로에 있으면 생성물이 깨진다. */
const escapeForBlockComment = (text) => text.replaceAll('*' + '/', '*\\/');

const header = (source, how) =>
  [
    '/* eslint-disable */',
    '/**',
    ' * 생성물. 손으로 고치지 않는다.',
    ` * 원본: ${escapeForBlockComment(source)}`,
    ` * 다시 만들기: ${how}`,
    ' */',
    '',
  ].join('\n');

const REGEN = 'pnpm --filter @web/api-client run generate';

/**
 * 비밀 이름의 칸(`current_password`·`tokenId` 같은 것)의 **타입 선언**(값 자리에 `components["schemas"][...]` 참조)은 값이 아닌데 비밀정보 스캔(clips-plaintext-credential)이
 * 평문 비밀번호로 읽는다(J31: access.yaml). 그 모양의 줄에만 억제 표시를 붙인다 — 값(따옴표 리터럴)이 있는 줄은 건드리지 않으므로
 * 생성물에 진짜 비밀값이 들어오면 그대로 걸린다.
 */
const SECRET_NAMED_TYPE_LINE = /^\s*[A-Za-z_]*(?:password|secret|token)[A-Za-z_]*\??: components\["schemas"\]\["[A-Za-z0-9_]+"\](?: \| null)?;$/i;
const markTypeOnlySecrets = (text) =>
  text
    .split('\n')
    .map((line) => (SECRET_NAMED_TYPE_LINE.test(line) ? `${line} // gitleaks:allow — 타입 선언(값이 아니다)` : line))
    .join('\n');

await mkdir(outDir, { recursive: true });

// 1. OpenAPI -> 타입
for (const [spec, out] of [
  ['data-query.yaml', 'data-query.ts'],
  ['ops-metrics.yaml', 'ops-metrics.ts'],
  ['log-onboarding.yaml', 'log-onboarding.ts'],
  ['device-registry.yaml', 'device-registry.ts'],
  ['ingest-config.yaml', 'ingest-config.ts'],
  ['content.yaml', 'content.ts'],
  // S19: 작업 실행(ADR-0007). 내보내기 상태·취소가 이 모양을 쓴다.
  ['jobs.yaml', 'jobs.ts'],
  // J31: 알람 목록·처리(S24)와 내 세션·권한 집합(S28). 알람 화면이 처리 단추를 숨기는 근거가 세션의 `permissions`다.
  ['alerting.yaml', 'alerting.ts'],
  ['access.yaml', 'access.ts'],
  // J34: 감사 조회·CSV·무결성 검사(S28)와 로그 전송 규칙·미리 보기·테스트·상태(S27). System › Access·Forwarding 화면.
  ['audit.yaml', 'audit.ts'],
  ['forwarding.yaml', 'forwarding.ts'],
  // J40: 보고서 만들기·이력·받기·다시 보내기·예약(H38). Report › 받기·예약·이력 화면.
  ['reports.yaml', 'reports.ts'],
  // OP2: 시스템 정보(판·프로파일·시스템 시간대·최근 백업·마지막 업그레이드)와 설정 백업·복원. Monitor › System·System › Backup 화면.
  ['system.yaml', 'system.ts'],
]) {
  const specPath = resolve(specRoot, 'openapi', spec);
  const ast = await openapiTS(new URL(`file://${specPath}`), {
    // 명세에 없는 필드를 타입이 허용하면 화면이 명세를 벗어난다.
    additionalProperties: false,
    alphabetize: true,
    emptyObjectsUnknown: true,
    // `default`가 있는 필드는 명세상 **선택** 필드다. 기본값이 있다고 필수로 바꾸면
    // 화면이 보내지 않아도 되는 값을 보내야 하는 것처럼 보인다.
    defaultNonNullable: false,
  });
  await writeFile(
    resolve(outDir, out),
    header(`spec/openapi/${spec}`, REGEN) + markTypeOnlySecrets(astToString(ast)),
    'utf8',
  );
  console.log(`generated src/generated/${out}  <-  spec/openapi/${spec}`);
}

// 1b. spec/content 위젯의 그리는 법(`Viz`) -> 타입
//
// content.yaml은 `viz`를 `x-json-schema`로 spec/content/widget.schema.json에 맡긴다(두 곳에 적지 않는다). 그래서 OpenAPI
// 생성물에서는 열린 객체다. 화면이 부품을 고르려면 모양이 필요하므로 **같은 JSON Schema에서** 타입을 만든다 — 손으로 쓰지 않는다.
// 그리는 법이 쓰는 정의만 OpenAPI `components.schemas`로 옮겨 openapi-typescript에 넘긴다(참조는 같은 이름으로 바꾼다).
{
  const widget = JSON.parse(await readFile(resolve(specRoot, 'content/widget.schema.json'), 'utf8'));
  const common = JSON.parse(await readFile(resolve(specRoot, 'content/common.schema.json'), 'utf8'));
  // `Viz`에서 시작해 참조를 따라가며 필요한 정의만 모은다(S10의 `Derive`·`RefLines`처럼 정의가 늘어도 목록을 고치지 않게).
  // 위젯 파일 안 참조(`#/$defs/X`)와 공통 파일 참조(`common.schema.json#/$defs/X`)만 따라간다. 그 밖(IR)을 쓰면 멈춘다.
  const schemas = {};
  const sourceOf = (ref) => {
    if (ref.startsWith('#/$defs/')) return { doc: widget, name: ref.slice('#/$defs/'.length) };
    if (ref.startsWith('common.schema.json#/$defs/')) return { doc: common, name: ref.slice('common.schema.json#/$defs/'.length) };
    throw new Error(`그리는 법 타입이 모르는 참조를 쓴다: ${ref}`);
  };
  const rewrite = (node, from) => {
    if (Array.isArray(node)) return node.map((child) => rewrite(child, from));
    if (node === null || typeof node !== 'object') return node;
    const out = {};
    for (const [key, value] of Object.entries(node)) {
      if (key === '$ref' && typeof value === 'string') {
        // 공통 파일 안의 `#/$defs/X`는 공통 파일의 정의다.
        const target = from === common && value.startsWith('#/$defs/') ? { doc: common, name: value.slice(8) } : sourceOf(value);
        collect(target.doc, target.name);
        out[key] = `#/components/schemas/${target.name}`;
      } else {
        out[key] = rewrite(value, from);
      }
    }
    return out;
  };
  const collect = (doc, name) => {
    if (name in schemas) return;
    const definition = doc.$defs[name];
    if (definition === undefined) throw new Error(`정의가 없다: ${name}`);
    schemas[name] = {};
    schemas[name] = rewrite(definition, doc);
  };
  collect(widget, 'Viz');
  const doc = { openapi: '3.1.0', info: { title: 'content viz', version: '0' }, paths: {}, components: { schemas } };
  const ast = await openapiTS(doc, {
    additionalProperties: false,
    alphabetize: true,
    emptyObjectsUnknown: true,
    defaultNonNullable: false,
  });
  await writeFile(
    resolve(outDir, 'content-viz.ts'),
    header('spec/content/widget.schema.json#/$defs/Viz (+ common.schema.json)', REGEN) + astToString(ast),
    'utf8',
  );
  console.log('generated src/generated/content-viz.ts  <-  spec/content/widget.schema.json (Viz)');
}

// 2. spec/ir/examples -> 예제 질의 (화면의 Q1~Q12 버튼)
//
// 예제 IR을 화면에 손으로 다시 적으면 spec/ir와 어긋난다. 그대로 끌어온다.
const kinds = ['search', 'stats'];
const entries = [];
for (const kind of kinds) {
  const dir = resolve(specRoot, 'ir/examples', kind);
  for (const file of (await readdir(dir)).filter((f) => f.endsWith('.json')).sort()) {
    const ir = JSON.parse(await readFile(resolve(dir, file), 'utf8'));
    entries.push({ id: basename(file, '.json'), kind, file: `spec/ir/examples/${kind}/${file}`, ir });
  }
}

const body = `
/** 질의 종류. \`search\`는 query.schema.json, \`stats\`는 aggregation.schema.json이다. */
export type IrExampleKind = 'search' | 'stats';

export interface IrExample {
  /** 파일 이름에서 온 식별자 (예: \`q07-top-n-src-ip\`). */
  readonly id: string;
  readonly kind: IrExampleKind;
  /** 원본 파일 경로. 화면에 출처로 보여준다. */
  readonly file: string;
  /** 예제의 \`$comment\`. 사람이 읽는 설명이다. */
  readonly comment: string;
  /** docs/architecture.md §13.1의 쿼리 세트 ID (Q1~Q12). */
  readonly querySetId: string;
  /** 예제 IR 본문 그대로. */
  readonly ir: Readonly<Record<string, unknown>>;
}

export const IR_EXAMPLES: readonly IrExample[] = ${JSON.stringify(
  entries.map((e) => ({
    id: e.id,
    kind: e.kind,
    file: e.file,
    comment: String(e.ir.$comment ?? ''),
    querySetId: (/^q(\d+)/.exec(e.id)?.[1] ?? '').replace(/^0?/, 'Q'),
    ir: e.ir,
  })),
  null,
  2,
)} as const;
`;

await writeFile(
  resolve(outDir, 'ir-examples.ts'),
  header('spec/ir/examples (search, stats)', REGEN) + body,
  'utf8',
);
console.log(`generated src/generated/ir-examples.ts  <-  spec/ir/examples (${entries.length}개)`);
