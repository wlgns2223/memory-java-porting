package com.innogrid.qemu;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Hugepage allocation helpers — ports hugepages_size/topology/allocate/reset and the locked update. */
public final class HugepageSupport {
    private static final ReentrantLock GLOBAL_LOCK = new ReentrantLock();
    private static final Pattern NODE_DIR = Pattern.compile("node(\\d+)");
    private static final Pattern HP_DIR   = Pattern.compile("hugepages-(\\d+)kB");

    private HugepageSupport() {}

    public static int size(VmConfig conf, int memSize) {
        if (!conf.hugepagesOn()) throw new IllegalStateException("hugepages option is not enabled");
        if (memSize <= 0 || (memSize & 1) == 1)
            throw new IllegalArgumentException(
                "memory size '" + memSize + "' is not a positive even integer; cannot use for hugepages");
        if (!chunkSizeSupported(2) && !chunkSizeSupported(1024))
            throw new IllegalStateException("your system doesn't support hugepages");

        if ("any".equals(conf.hugepages)) {
            if (chunkSizeSupported(1024) && (memSize & 1023) == 0) return 1024;
            if (chunkSizeSupported(2)) return 2;
            throw new IllegalStateException(
                "host only supports 1024 GB hugepages, but requested size '" + memSize
                    + "' is not a multiple of 1024 MB");
        }

        int hp = Integer.parseInt(conf.hugepages);
        if (!chunkSizeSupported(hp))
            throw new IllegalStateException("your system doesn't support hugepages of " + hp + " MB");
        if (memSize % hp != 0)
            throw new IllegalArgumentException(
                "Memory size " + memSize + " is not a multiple of the requested hugepages size " + hp);
        return hp;
    }

    public static String mountPath(int sizeMb) {
        return "/run/hugepages/kvm/" + (sizeMb * 1024) + "kB";
    }

    public static long nr(int memSize, int hpSize) { return memSize / hpSize; }

    public static boolean chunkSizeSupported(int sizeMb) {
        return new File("/sys/kernel/mm/hugepages/hugepages-" + (sizeMb * 1024) + "kB").isDirectory();
    }

    /** Snapshot of host nr_hugepages: sizeMb -> nodeId -> nr. */
    public static Map<Integer, Map<Integer, Long>> hostTopology() {
        Map<Integer, Map<Integer, Long>> out = new HashMap<>();
        File[] nodes = new File("/sys/devices/system/node/").listFiles();
        if (nodes == null) return out;
        for (File node : nodes) {
            Matcher nm = NODE_DIR.matcher(node.getName());
            if (!nm.matches()) continue;
            int nodeId = Integer.parseInt(nm.group(1));
            File[] hps = new File(node, "hugepages").listFiles();
            if (hps == null) continue;
            for (File hp : hps) {
                Matcher hm = HP_DIR.matcher(hp.getName());
                if (!hm.matches()) continue;
                int sizeMb = Integer.parseInt(hm.group(1)) / 1024;
                long nr = readLong(new File(hp, "nr_hugepages"));
                out.computeIfAbsent(sizeMb, k -> new HashMap<>()).put(nodeId, nr);
            }
        }
        return out;
    }

    /**
     * Allocate hugepages on each (size, node) pair to satisfy `requested`.
     * On failure, restore from `hostInitial` and throw.
     */
    public static void allocate(Map<Integer, Map<Integer, Long>> requested,
                                Map<Integer, Map<Integer, Long>> hostInitial) {
        for (var sizeEntry : requested.entrySet()) {
            int size = sizeEntry.getKey();
            for (var nodeEntry : sizeEntry.getValue().entrySet()) {
                int node = nodeEntry.getKey();
                long want = nodeEntry.getValue();
                String base = "/sys/devices/system/node/node" + node
                    + "/hugepages/hugepages-" + (size * 1024) + "kB/";
                long free = readLong(new File(base + "free_hugepages"));
                long nr   = readLong(new File(base + "nr_hugepages"));

                if (want > free) {
                    long need = want - free;
                    writeFile(new File(base + "nr_hugepages"), String.valueOf(nr + need));
                    free = readLong(new File(base + "free_hugepages"));
                    if (free < want) {
                        reset(hostInitial);
                        throw new IllegalStateException("hugepage allocation failed");
                    }
                }
            }
        }
    }

    public static void reset(Map<Integer, Map<Integer, Long>> hostInitial) {
        for (var sizeEntry : hostInitial.entrySet()) {
            int size = sizeEntry.getKey();
            for (var nodeEntry : sizeEntry.getValue().entrySet()) {
                int node = nodeEntry.getKey();
                long nr = nodeEntry.getValue();
                String path = "/sys/devices/system/node/node" + node
                    + "/hugepages/hugepages-" + (size * 1024) + "kB/nr_hugepages";
                writeFile(new File(path), String.valueOf(nr));
            }
        }
    }

    /** Roll the global nr_hugepages count back to the boot-cmdline default for each requested size. */
    public static void preDeallocate(Map<Integer, Map<Integer, Long>> requested) {
        for (int size : requested.keySet()) {
            String path = "/sys/kernel/mm/hugepages/hugepages-" + (size * 1024) + "kB/nr_hugepages";
            writeFile(new File(path), String.valueOf(defaultNrHugepages(size)));
        }
    }

    public static long defaultNrHugepages(int sizeMb) {
        try {
            String cmdline = Files.readString(Path.of("/proc/cmdline")).trim();
            int parsedSize = 2; // default
            for (String arg : cmdline.split("\\s+")) {
                if (arg.equals("hugepagesz=2M")) parsedSize = 2;
                else if (arg.equals("hugepagesz=1G")) parsedSize = 1024;
                else if (arg.startsWith("hugepages=") && parsedSize == sizeMb) {
                    return Long.parseLong(arg.substring("hugepages=".length()));
                }
            }
        } catch (IOException ignored) {}
        return 0;
    }

    /** Run `code` while holding a process-wide lock — replaces lock_file("/var/lock/hugepages.lck"). */
    public static void updateLocked(Runnable code) {
        boolean got;
        try {
            got = GLOBAL_LOCK.tryLock(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("interrupted while waiting for hugepages lock", e);
        }
        if (!got) throw new IllegalStateException("could not acquire hugepages lock within 60s");
        try { code.run(); } finally { GLOBAL_LOCK.unlock(); }
    }

    private static long readLong(File f) {
        try {
            return Long.parseLong(Files.readString(f.toPath()).trim().split("\n")[0].trim());
        } catch (IOException e) { throw new RuntimeException(e); }
    }

    private static void writeFile(File f, String value) {
        try { Files.writeString(f.toPath(), value); }
        catch (IOException e) { throw new RuntimeException(e); }
    }
}
