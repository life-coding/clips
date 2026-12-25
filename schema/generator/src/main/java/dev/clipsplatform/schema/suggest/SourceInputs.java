package dev.clipsplatform.schema.suggest;

import dev.clipsplatform.data.schema.suggest.FieldInput;
import dev.clipsplatform.data.schema.suggest.InputLimits;
import dev.clipsplatform.data.schema.suggest.ModuleInput;
import dev.clipsplatform.data.schema.suggest.content.SourceSchema;
import dev.clipsplatform.data.schema.suggest.content.StandardType;
import dev.clipsplatform.data.schema.suggest.content.TypeTable;


import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 원천 {@code log-schema.json}을 제안 엔진 입력으로 바꾼다 (일괄 도구용).
 *
 * <p>원천 해석(칸 이름 중복 해소, 타입 표준화)은 생성기와 같은 코드({@link SourceSchema}, {@link TypeTable})를 쓴다 —
 * 초안의 {@code from} 이름이 확정 매핑·생성기가 쓰는 이름과 같아야 사람이 그대로 옮길 수 있다.
 * 읽기 전에 파일 크기를, 읽은 뒤 모듈·칸 수를 상한({@link InputLimits})으로 검사한다.
 */
final class SourceInputs {

    private SourceInputs() {
    }

    /**
     * @throws IllegalStateException 파일이 상한보다 크거나 모듈 수가 상한을 넘을 때
     * @throws IllegalArgumentException 칸 수·문자열 길이가 상한을 넘거나 모듈 키가 파일 이름으로 안전하지 않을 때
     */
    static List<ModuleInput> load(Path schemaDir) {
        Path source = schemaDir.resolve("log-schema.json");
        try {
            long size = Files.size(source);
            if (size > InputLimits.MAX_SOURCE_BYTES) {
                throw new IllegalStateException(source + ": 크기 " + size + "바이트가 상한 "
                        + InputLimits.MAX_SOURCE_BYTES + "바이트를 넘는다");
            }
        } catch (IOException e) {
            throw new UncheckedIOException("원천 스키마 크기 확인 실패: " + source, e);
        }
        SourceSchema schema = SourceSchema.load(source);
        if (schema.modules().size() > InputLimits.MAX_MODULES) {
            throw new IllegalStateException(source + ": 모듈 " + schema.modules().size() + "개가 상한 "
                    + InputLimits.MAX_MODULES + "개를 넘는다");
        }
        TypeTable typeTable = TypeTable.load(schemaDir.resolve("types.json"), schemaDir.resolve("type-overrides.json"));
        List<ModuleInput> modules = new ArrayList<>();
        for (SourceSchema.SourceModule module : schema.modules().values()) {
            if (module.fields().size() > InputLimits.MAX_FIELDS_PER_MODULE) {
                throw new IllegalArgumentException("모듈 '" + module.key() + "'의 칸 " + module.fields().size()
                        + "개가 상한 " + InputLimits.MAX_FIELDS_PER_MODULE + "개를 넘는다");
            }
            List<FieldInput> fields = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (SourceSchema.SourceField field : module.fields()) {
                fields.add(new FieldInput(field.columnIndex(), distinctName(field, seen), field.section(), field.displayName(),
                        field.searchIndex(), resolveType(typeTable, module.key(), field), field.description(),
                        field.example()));
            }
            modules.add(new ModuleInput(module.key(), module.logName(), module.device(), fields));
        }
        return modules;
    }

    /**
     * 원천에는 section까지 같은 칸 이름이 한 모듈에 두 번 나오는 일이 있다(아직 매핑하지 않은 모듈의 원천 오류,
     * 예: {@code Anti-Spoofing_Protection_TCP_Auth}의 {@code data.expire_time}). 생성기는 PoC 모듈만 보므로 겪지 않는다.
     * 엔진은 칸 이름이 유일해야 하므로 두 번째부터 {@code @<칸 번호>}를 붙여 구분한다 — 초안에서 그대로 보이므로
     * 사람이 원천을 고칠 대상으로 알아볼 수 있다.
     */
    private static String distinctName(SourceSchema.SourceField field, Set<String> seen) {
        String name = field.uniqueName();
        if (!seen.add(name)) {
            name = name + "@" + field.columnIndex();
            seen.add(name);
        }
        return name;
    }

    private static Optional<StandardType> resolveType(TypeTable typeTable, String moduleKey,
                                                      SourceSchema.SourceField field) {
        try {
            return Optional.of(typeTable.resolve(moduleKey, field));
        } catch (IllegalStateException e) {
            // 표준화하지 못한 표기(types.json의 unmappable_notations)다. 생성기에서는 빌드 실패지만 생성기는 PoC 모듈만
            // 보고, 이 도구는 아직 매핑하지 않은 모듈까지 본다. 타입을 모르는 칸으로 두고 example 모양으로 판단한다 —
            // 초안의 source_type이 비어 있어 사람이 알아볼 수 있다.
            return Optional.empty();
        }
    }
}
