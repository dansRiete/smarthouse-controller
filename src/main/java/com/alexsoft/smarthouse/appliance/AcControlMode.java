package com.alexsoft.smarthouse.appliance;

public enum AcControlMode {
  TEMP,
  AH;

  public static AcControlMode fromString(String raw) {
    if (raw == null || raw.isBlank()) {
      return TEMP;
    }
    String normalized = raw.trim().toUpperCase();
    if ("AH".equals(normalized) || "HUMIDITY".equals(normalized)) {
      return AH;
    }
    if ("TEMP".equals(normalized) || "TEMPERATURE".equals(normalized)) {
      return TEMP;
    }
    throw new IllegalArgumentException("Unsupported AC control mode: " + raw);
  }
}
