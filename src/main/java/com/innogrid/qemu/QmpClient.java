package com.innogrid.qemu;

import java.util.List;
import java.util.Map;

/** QMP transport seam — replaces Perl's mon_cmd / qemu_objectdel / qemu_devicedel. */
public interface QmpClient {

    boolean vmRunningLocally(String vmid);

    /** Generic QMP command. Throws RuntimeException on QMP error. */
    void monCmd(String vmid, String command, Map<String, Object> args);

    /** Wrapper for query-memory-devices. */
    List<MemoryDevice> queryMemoryDevices(String vmid);
}
