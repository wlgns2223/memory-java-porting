package com.innogrid.qemu;

/** Persists VM config — replaces Perl's PVE::QemuConfig->write_config. */
public interface ConfigStore {
    void write(String vmid, VmConfig conf);
}
