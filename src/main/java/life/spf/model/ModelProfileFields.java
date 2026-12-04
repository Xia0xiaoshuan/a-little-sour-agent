package life.spf.model;

final class ModelProfileFields {
    private ModelProfileFields() {
    }

    static String required(String value, String field, int maxLength) {
        if (value == null) {
            throw new IllegalArgumentException(field);
        }
        String stripped = value.strip();
        if (stripped.isEmpty()) {
            throw new IllegalArgumentException(field);
        }
        if (stripped.length() > maxLength) {
            throw new IllegalArgumentException(field);
        }
        return stripped;
    }
}
