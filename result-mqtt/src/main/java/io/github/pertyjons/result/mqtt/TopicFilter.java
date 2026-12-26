package io.github.pertyjons.result.mqtt;

record TopicFilter(String value, String[] levels) {
  TopicFilter(String value) {
    this(value, value.split("/", -1));
    if (value.isEmpty() || value.startsWith("$share/"))
      throw new IllegalArgumentException("Invalid or shared filter");
    for (int i = 0; i < levels.length; i++) {
      var part = levels[i];
      if ((part.contains("#") && (!part.equals("#") || i != levels.length - 1))
          || (part.contains("+") && !part.equals("+")))
        throw new IllegalArgumentException("Invalid wildcard");
    }
  }

  boolean wildcard() {
    return value.contains("#") || value.contains("+");
  }

  boolean matches(String topic) {
    return wildcard() ? intersects(topic, topic.split("/", -1)) : value.equals(topic);
  }

  boolean intersects(TopicFilter other) {
    return intersects(other.value, other.levels);
  }

  private boolean intersects(String other, String[] parts) {
    if (value.startsWith("$") != other.startsWith("$")) return false;
    // The only possible common name for these filters would be the forbidden empty topic.
    if ((value.equals("/#") && other.equals("+")) || (other.equals("/#") && value.equals("+")))
      return false;
    for (int i = 0; ; i++) {
      String a = i < levels.length ? levels[i] : null;
      String b = i < parts.length ? parts[i] : null;
      if ("#".equals(a) || "#".equals(b)) return true;
      if (a == null || b == null) return a == null && b == null;
      if (!a.equals("+") && !b.equals("+") && !a.equals(b)) return false;
    }
  }
}
