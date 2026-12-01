package dev.clipsplatform.schema;

import java.nio.file.Path;

/**
 * 테스트가 콘텐츠와 spec/을 찾는 자리. 경로는 Gradle이 시스템 속성으로 넘긴다
 * (schema/generator/build.gradle.kts).
 */
final class TestSchema {

    /** 레지스트리는 읽기만 하고 불변이라 테스트 전체가 하나를 함께 쓴다(로딩이 1MB 파싱이다). */
    private static final Registry REGISTRY = Registry.load(schemaDir());

    private TestSchema() {
    }

    static Path schemaDir() {
        return Path.of(requiredProperty("clips.schemaDir"));
    }

    static Path specDir() {
        return Path.of(requiredProperty("clips.specDir"));
    }

    static Registry registry() {
        return REGISTRY;
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalStateException("시스템 속성 '" + name + "'이 없다. "
                    + "schema/generator/build.gradle.kts의 test 설정을 본다");
        }
        return value;
    }
}
