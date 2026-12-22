package com.bakalis.wfstack.util;

/** A failure with a message meant for the user and the exit code the command should return. */
public class WfstackException extends RuntimeException {
  private final int exitCode;

  public WfstackException(String message) {
    this(message, null);
  }

  public WfstackException(String message, Throwable cause) {
    this(message, 1, cause);
  }

  public WfstackException(String message, int exitCode, Throwable cause) {
    super(message, cause);
    this.exitCode = exitCode;
  }

  public int exitCode() {
    return exitCode;
  }
}
