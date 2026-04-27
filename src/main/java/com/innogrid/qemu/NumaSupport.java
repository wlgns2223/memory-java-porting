package com.innogrid.qemu;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** NUMA helpers — ports parse_numa, get_numa_node_list, get_numa_guest_to_host_map, print_numa_hostnodes. */
public final class NumaSupport {
    public static final int MAX_NUMA = 8;

    private NumaSupport() {}

    public static VmConfig.NumaConfig parseNuma(String data) {
        VmConfig.NumaConfig c = new VmConfig.NumaConfig();
        if (data == null) return c;
        for (String part : data.split(",")) {
            int eq = part.indexOf('=');
            if (eq < 0) continue;
            String k = part.substring(0, eq).trim();
            String v = part.substring(eq + 1).trim();
            switch (k) {
                case "cpus"      -> c.cpus      = parseNumberSets(v);
                case "memory"    -> c.memory    = Integer.parseInt(v);
                case "hostnodes" -> c.hostnodes = parseNumberSets(v);
                case "policy"    -> c.policy    = v;
            }
        }
        return c;
    }

    /** "0-3;5;7-9" -> [[0,3],[5,5],[7,9]] */
    public static List<int[]> parseNumberSets(String s) {
        List<int[]> out = new ArrayList<>();
        for (String range : s.split(";")) {
            String[] parts = range.split("-");
            int start = Integer.parseInt(parts[0].trim());
            int end   = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : start;
            out.add(new int[]{start, end});
        }
        return out;
    }

    /** Guest NUMA node IDs in use. Falls back to one node per socket. */
    public static List<Integer> numaNodeList(VmConfig conf) {
        List<Integer> map = new ArrayList<>();
        for (int i = 0; i < MAX_NUMA; i++) {
            if (conf.numaNodes.get(i) != null) map.add(i);
        }
        if (!map.isEmpty()) return map;
        for (int i = 0; i < conf.sockets(); i++) map.add(i);
        return map;
    }

    /** Guest-node -> host-node string mapping. Only valid when each guest node maps to one host node. */
    public static Map<Integer, String> guestToHostMap(VmConfig conf) {
        Map<Integer, String> map = new HashMap<>();
        for (int i = 0; i < MAX_NUMA; i++) {
            String entry = conf.numaNodes.get(i);
            if (entry == null) continue;
            VmConfig.NumaConfig n = parseNuma(entry);
            map.put(i, printHostnodes(n.hostnodes));
        }
        if (!map.isEmpty()) return map;
        for (int i = 0; i < conf.sockets(); i++) map.put(i, String.valueOf(i));
        return map;
    }

    /** Stringify hostnode ranges as QEMU expects ("0,2-3"); also validates each node exists on the host. */
    public static String printHostnodes(List<int[]> ranges) {
        if (ranges == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int[] r : ranges) {
            if (sb.length() > 0) sb.append(',');
            sb.append(r[0]);
            if (r[1] != r[0]) sb.append('-').append(r[1]);
            for (int i = r[0]; i <= r[1]; i++) {
                if (!hostNumanodeExists(i))
                    throw new IllegalStateException("host NUMA node" + i + " doesn't exist");
            }
        }
        return sb.toString();
    }

    public static boolean hostNumanodeExists(int id) {
        return new File("/sys/devices/system/node/node" + id).isDirectory();
    }
}
