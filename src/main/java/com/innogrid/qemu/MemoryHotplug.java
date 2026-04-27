package com.innogrid.qemu;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Java port of qemu_memory_hotplug from PVE::QemuServer::Memory.
 *
 * Plug path: object-add (memory-backend-{ram|file}) -> device_add (pc-dimm).
 * Unplug path: device_del (with retry/poll) -> object-del.
 * DIMMs are distributed round-robin across the guest NUMA node list.
 */
public class MemoryHotplug {
    public static final int STATIC_MEM_MB = 1024;
    private static final Pattern DIMM_NAME = Pattern.compile("^dimm(\\d+)$");

    private final QmpClient qmp;
    private final ConfigStore configStore;
    private final MaxMemoryCalculator maxMemCalc;

    public MemoryHotplug(QmpClient qmp, ConfigStore configStore, MaxMemoryCalculator maxMemCalc) {
        this.qmp = qmp;
        this.configStore = configStore;
        this.maxMemCalc = maxMemCalc;
    }

    /** Returns the new value of conf.memory after the hot plug operation. */
    public String hotplug(String vmid, VmConfig conf, String value) {
        if (!qmp.vmRunningLocally(vmid)) return value;

        VmConfig.MemoryConfig oldMem = VmConfig.MemoryConfig.parse(conf.memory);
        VmConfig.MemoryConfig newMem = VmConfig.MemoryConfig.parse(value);
        if (oldMem.current == newMem.current) return value;

        int memory = oldMem.current;
        int target = newMem.current;

        int sockets = conf.sockets();
        int staticMemory = STATIC_MEM_MB;
        if (conf.hugepagesOn() && conf.hugepages1G()) staticMemory *= sockets;

        if (target < staticMemory)
            throw new IllegalArgumentException("memory can't be lower than " + staticMemory + " MB");
        long maxMem = maxMemCalc.compute(conf);
        if (target > maxMem)
            throw new IllegalArgumentException("you cannot add more memory than max mem " + maxMem + " MB!");

        if (target > memory) {
            plug(vmid, conf, newMem, target, staticMemory);
        } else {
            unplug(vmid, conf, newMem, memory, target);
        }
        return conf.memory;
    }

    // ---------------------------------------------------------------- DIMM iterator

    @FunctionalInterface
    public interface DimmCallback { void apply(DimmIteration d); }

    public static final class DimmIteration {
        public final String name;
        public final int dimmSizeMb;
        public final int numaNode;
        public final int currentSizeMb;  // cumulative including this DIMM
        public final int targetMb;

        DimmIteration(String name, int dimmSizeMb, int numaNode, int currentSizeMb, int targetMb) {
            this.name = name;
            this.dimmSizeMb = dimmSizeMb;
            this.numaNode = numaNode;
            this.currentSizeMb = currentSizeMb;
            this.targetMb = targetMb;
        }
    }

    /**
     * Iterates the QEMU DIMM layout: 32 DIMMs per "row" of equal size, then size doubles.
     * Round-robin distribution across the guest NUMA node list. Stops once cumulative >= target.
     */
    public static void forEachDimm(VmConfig conf, int targetMb, int staticMemoryMb, DimmCallback cb) {
        int dimmId = 0;
        int currentSize = staticMemoryMb;
        int dimmSize = (conf.hugepagesOn() && conf.hugepages1G()) ? 1024 : 512;

        if (currentSize == targetMb) return;

        List<Integer> numaMap = NumaSupport.numaNodeList(conf);

        for (int j = 0; j < 8; j++) {
            for (int i = 0; i < 32; i++) {
                String name = "dimm" + dimmId++;
                int numaNode = numaMap.get(i % numaMap.size());
                currentSize += dimmSize;
                cb.apply(new DimmIteration(name, dimmSize, numaNode, currentSize, targetMb));
                if (currentSize >= targetMb) return;
            }
            dimmSize *= 2;
        }
    }

    // ---------------------------------------------------------------- plug

    private void plug(String vmid, VmConfig conf, VmConfig.MemoryConfig newMem,
                      int targetMb, int staticMemoryMb) {

        AtomicReference<Map<Integer, String>> numaHostmap = new AtomicReference<>();

        forEachDimm(conf, targetMb, staticMemoryMb, dimm -> {
            // Skip slots already filled at boot and earlier hotplugs.
            if (dimm.currentSizeMb <= VmConfig.MemoryConfig.parse(conf.memory).current) return;

            String memId = "mem-" + dimm.name;
            long sizeBytes = (long) dimm.dimmSizeMb * 1024L * 1024L;

            if (conf.hugepagesOn()) {
                if (numaHostmap.get() == null) numaHostmap.set(NumaSupport.guestToHostMap(conf));

                int hpSize = HugepageSupport.size(conf, dimm.dimmSizeMb);
                String path = HugepageSupport.mountPath(hpSize);
                int hostNode = Integer.parseInt(numaHostmap.get().get(dimm.numaNode));

                Map<Integer, Map<Integer, Long>> wanted = new HashMap<>();
                wanted.computeIfAbsent(hpSize, k -> new HashMap<>())
                      .put(hostNode, HugepageSupport.nr(dimm.dimmSizeMb, hpSize));

                HugepageSupport.updateLocked(() -> {
                    Map<Integer, Map<Integer, Long>> hostInitial = HugepageSupport.hostTopology();
                    HugepageSupport.allocate(wanted, hostInitial);

                    Map<String, Object> args = new LinkedHashMap<>();
                    args.put("qom-type", "memory-backend-file");
                    args.put("id", memId);
                    args.put("size", sizeBytes);
                    args.put("mem-path", path);
                    args.put("share", true);
                    args.put("prealloc", true);

                    try {
                        qmp.monCmd(vmid, "object-add", args);
                    } catch (RuntimeException e) {
                        HugepageSupport.reset(hostInitial);
                        throw e;
                    }
                    HugepageSupport.preDeallocate(wanted);
                });
            } else {
                try {
                    qmp.monCmd(vmid, "object-add", Map.of(
                        "qom-type", "memory-backend-ram",
                        "id", memId,
                        "size", sizeBytes
                    ));
                } catch (RuntimeException e) {
                    silentObjectDel(vmid, memId);
                    throw e;
                }
            }

            try {
                qmp.monCmd(vmid, "device_add", Map.of(
                    "driver", "pc-dimm",
                    "id", dimm.name,
                    "memdev", memId,
                    "node", dimm.numaNode
                ));
            } catch (RuntimeException e) {
                silentObjectDel(vmid, memId);
                throw e;
            }

            // Persist after every successful module hotplug — partial progress survives errors.
            newMem.current = dimm.currentSizeMb;
            conf.memory = newMem.print();
            configStore.write(vmid, conf);
        });
    }

    // ---------------------------------------------------------------- unplug

    private void unplug(String vmid, VmConfig conf, VmConfig.MemoryConfig newMem,
                        int initialSizeMb, int targetMb) {
        List<MemoryDevice> dimms = qmp.queryMemoryDevices(vmid).stream()
            .filter(d -> DIMM_NAME.matcher(d.id()).matches())
            .sorted(Comparator.comparingInt((MemoryDevice d) -> dimmIndex(d.id())).reversed())
            .toList();

        int currentSize = initialSizeMb;
        for (MemoryDevice d : dimms) {
            int dimmSizeMb = (int) (d.size() / 1024L / 1024L);
            if (currentSize <= targetMb) break;

            System.out.println("try to unplug memory dimm " + d.id());

            int retry = 0;
            while (true) {
                try { qmp.monCmd(vmid, "device_del", Map.of("id", d.id())); }
                catch (RuntimeException ignored) { /* swallow — guest may not have responded yet */ }

                sleep(3000);

                boolean stillThere = qmp.queryMemoryDevices(vmid).stream()
                    .anyMatch(x -> x.id().equals(d.id()));
                if (!stillThere) break;
                if (retry > 5) throw new IllegalStateException("error unplug memory module: " + d.id());
                retry++;
            }

            currentSize -= dimmSizeMb;
            newMem.current = currentSize;
            conf.memory = newMem.print();
            silentObjectDel(vmid, "mem-" + d.id());
            configStore.write(vmid, conf);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static int dimmIndex(String name) {
        Matcher m = DIMM_NAME.matcher(name);
        return m.matches() ? Integer.parseInt(m.group(1)) : -1;
    }

    private void silentObjectDel(String vmid, String id) {
        try { qmp.monCmd(vmid, "object-del", Map.of("id", id)); }
        catch (RuntimeException ignored) {}
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("interrupted", e);
        }
    }

    /** Replaces get_max_mem from the Perl side — left to the caller since it depends on host CPUID. */
    @FunctionalInterface
    public interface MaxMemoryCalculator {
        long compute(VmConfig conf);
    }
}
