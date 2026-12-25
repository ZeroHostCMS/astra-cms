package io.astra.apps.pos;

import java.util.List;
import java.util.Map;

/** One object of a price book's content, read by name. A field without a value is left out of the content. */
record Fields(Map<?, ?> values) {

    String text(String field) { return values.get(field) == null ? null : values.get(field).toString(); }

    /** Zero when it is left out. */
    long whole(String field) { return values.get(field) instanceof Number n ? n.longValue() : 0; }

    List<String> texts(String field) { return all(field).stream().map(Object::toString).toList(); }

    List<Number> numbers(String field) { return all(field).stream().map(Number.class::cast).toList(); }

    Fields[] list(String field) { return all(field).stream().map(o -> new Fields((Map<?, ?>) o)).toArray(Fields[]::new); }

    private List<?> all(String field) { return values.get(field) instanceof List<?> list ? list : List.of(); }
}
