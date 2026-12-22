package com.bakalis.wfstack.compat;

/** A problem in the config or the stack. The location is "file:line:column", or null. */
public record Finding(Level level, String message, String location) {
  public enum Level {
    ERROR,
    WARNING
  }

  public boolean isError() {
    return level == Level.ERROR;
  }

  @Override
  public String toString() {
    return location == null ? message : location + ": " + message;
  }
}
