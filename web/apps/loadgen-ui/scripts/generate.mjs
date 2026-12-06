// spec/openapi/loadgen.yaml -> src/generated/loadgen.ts
//
// API 타입은 손으로 쓰지 않는다 (docs/coding-rules.md §4 TypeScript). web/api-client는 콘솔(J) 담당이라
// 건드리지 않고 이 앱 안에서 만든다(B3 §결정 8). 생성물은 커밋한다 — spec 변경이 diff로 드러나게.
import { mkdir, writeFile } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import openapiTS, { astToString } from 'openapi-typescript';

const here = dirname(fileURLToPath(import.meta.url));
const specPath = resolve(here, '../../../../spec/openapi/loadgen.yaml');
const outPath = resolve(here, '../src/generated/loadgen.ts');

const ast = await openapiTS(pathToFileURL(specPath), {
  // 명세에 없는 필드를 타입이 허용하면 화면이 명세를 벗어난다.
  additionalProperties: false,
  defaultNonNullable: false,
});
const header = [
  '/**',
  ' * 생성물. 손으로 고치지 않는다.',
  ' * 원본: spec/openapi/loadgen.yaml',
  ' * 다시 만들기: pnpm --filter loadgen-ui run generate',
  ' */',
  '',
].join('\n');
await mkdir(dirname(outPath), { recursive: true });
await writeFile(outPath, header + astToString(ast), 'utf8');
console.warn(`생성: ${outPath}`);
