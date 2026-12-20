package dev.clipsplatform.data.query;

import java.util.List;

/** 결과 행의 필드를 하나씩 훑는다. 객체를 새로 만들지 않기 위해 커서로 둔다. */
public interface ResultFieldCursor {

    boolean next();

    String name();

    FieldValueType type();

    CharSequence stringValue();

    long longValue();

    double doubleValue();

    boolean boolValue();

    byte[] ipValue();

    long timestampMicrosValue();

    List<? extends CharSequence> stringListValue();

    long[] longListValue();
}
