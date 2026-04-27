package com.innogrid.qemu;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Plain holder for the subset of VM config the hot plug path reads. */
public class VmConfig {
    public String memory;            // raw, e.g. "4096" or "current=4096"
    public Integer sockets;
    public Integer cores;
    public boolean numa;
    public String hugepages;         // null | "any" | "2" | "1024"
    public String cpu;               // raw cpu property string (used by max-mem calc)
    public final Map<Integer, String> numaNodes = new HashMap<>(); // numa0..numa7

    public int sockets()       { return sockets != null ? sockets : 1; }
    public int cores()         { return cores != null ? cores : 1; }
    public boolean hugepagesOn() { return hugepages != null; }
    public boolean hugepages1G() { return "1024".equals(hugepages); }

    /** Parsed view of the `memory` config string. */
    public static class MemoryConfig {
        public int current;

        public MemoryConfig(int current) { this.current = current; }

        public static MemoryConfig parse(String value) {
            if (value == null) return new MemoryConfig(512);
            try {
                return new MemoryConfig(Integer.parseInt(value.trim()));
            } catch (NumberFormatException ignored) {
                // fall through to key=value form
            }
            for (String part : value.split(",")) {
                int eq = part.indexOf('=');
                if (eq < 0) continue;
                if ("current".equals(part.substring(0, eq).trim())) {
                    return new MemoryConfig(Integer.parseInt(part.substring(eq + 1).trim()));
                }
            }
            return new MemoryConfig(512);
        }

        public String print() { return "current=" + current; }
    }

    /** Parsed view of a single numaN= entry. */
    public static class NumaConfig {
        public List<int[]> cpus;       // list of [start,end] inclusive ranges
        public Integer memory;          // MB
        public List<int[]> hostnodes;   // list of [start,end] inclusive ranges
        public String policy;           // preferred|bind|interleave
    }
}
