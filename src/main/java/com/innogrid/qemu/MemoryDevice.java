package com.innogrid.qemu;

/** Mirrors the per-DIMM payload returned by QMP query-memory-devices. */
public record MemoryDevice(String id, int node, long addr, long size, int slot) {}
