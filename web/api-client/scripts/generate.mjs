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

await mkdir(outDir, { recursive: true });

// 1. OpenAPI -> 타입
for (const [spec, out] of [
  ['data-query.yaml', 'data-query.ts'],
  ['ops-metrics.yaml', 'ops-metrics.ts'],
  ['log-onboarding.yaml', 'log-onboarding.ts'],
  ['device-registry.yaml', 'device-registry.ts'],
  ['ingest-config.yaml', 'ingest-config.ts'],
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
    header(`spec/openapi/${spec}`, REGEN) + astToString(ast),
    'utf8',
  );
  console.log(`generated src/generated/${out}  <-  spec/openapi/${spec}`);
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
