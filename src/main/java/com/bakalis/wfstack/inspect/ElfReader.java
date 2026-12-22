package com.bakalis.wfstack.inspect;

/** Reads the CPU architecture from an ELF header. */
final class ElfReader {
  static final int HEADER_BYTES = 20;
  static final String X86_64 = "x86-64";
  static final String AARCH64 = "aarch64";

  private ElfReader() {}

  /** Returns the architecture, or null when the bytes are not an ELF header. */
  static String architecture(byte[] header) {
    if (header.length < HEADER_BYTES
        || header[0] != 0x7f
        || header[1] != 'E'
        || header[2] != 'L'
        || header[3] != 'F') {
      return null;
    }
    boolean littleEndian = header[5] == 1;
    int first = header[18] & 0xff;
    int second = header[19] & 0xff;
    int machine = littleEndian ? second << 8 | first : first << 8 | second;
    return switch (machine) {
      case 3 -> "x86";
      case 8 -> "mips";
      case 20 -> "ppc";
      case 21 -> "ppc64";
      case 22 -> "s390x";
      case 40 -> "arm";
      case 62 -> X86_64;
      case 183 -> AARCH64;
      case 243 -> "riscv";
      case 258 -> "loongarch";
      default -> "machine-" + machine;
    };
  }
}
