package com.winlator.cmod.sysvshm;

import android.os.Build;
import android.os.SharedMemory;
import android.system.ErrnoException;
import android.util.SparseArray;

import com.winlator.cmod.core.XServerTelemetry;
import com.winlator.cmod.xconnector.XConnectorEpoll;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

public class SysVSharedMemory {
    private final SparseArray<SHMemory> shmemories = new SparseArray<>();
    private int maxSHMemoryId = 0;

    static {
        System.loadLibrary("winlator");
    }

    private static class SHMemory {
        private int fd;
        private long size;
        private ByteBuffer data;
        private SharedMemory sharedMemoryOwner;
        private int attachCount = 0;
        private boolean pendingDelete = false;
    }

    public int getFd(int shmid) {
        synchronized (shmemories) {
            SHMemory shmemory = shmemories.get(shmid);
            return shmemory != null ? shmemory.fd : -1;
        }
    }

    public int get(long size) {
        synchronized (shmemories) {
            int index = shmemories.size();
            SharedMemory owner = null;
            String backend = "ashmem";
            int fd = ashmemCreateRegion(index, size);
            if (fd < 0 && size > 0 && size <= Integer.MAX_VALUE) {
                backend = "memfd";
                fd = createMemoryFd("sysvshm-" + index, (int) size);
            }
            if (fd < 0 && size > 0 && size <= Integer.MAX_VALUE) {
                backend = "SharedMemory";
                owner = createSharedMemoryOwner("sysvshm-" + index, (int) size);
                if (owner != null) {
                    fd = getSharedMemoryFd(owner);
                    if (fd < 0) {
                        closeSharedMemoryQuietly(owner);
                        owner = null;
                    }
                }
            }
            if (fd < 0) {
                XServerTelemetry.log("SysVSHM-ERR", "All SHM allocators failed for size=" + size);
                return -1;
            }

            SHMemory shmemory = new SHMemory();
            int id = ++maxSHMemoryId;
            shmemory.fd = fd;
            shmemory.size = size;
            shmemory.sharedMemoryOwner = owner;
            shmemories.put(id, shmemory);
            if (id <= 10) {
                XServerTelemetry.log("SysVSHM", "Allocated shmid=" + id + " size=" + size + " backend=" + backend + " fd=" + fd);
            }
            return id;
        }
    }

    /**
     * Marks a segment for deletion. If an X11 consumer still holds an attached ByteBuffer mapping,
     * the unmap and FD close are deferred until the last consumer calls detach(), preventing
     * use-after-munmap in MIT-SHM PutImage.
     */
    public void delete(int shmid) {
        synchronized (shmemories) {
            SHMemory shmemory = shmemories.get(shmid);
            if (shmemory == null) return;
            if (shmemory.attachCount > 0) {
                shmemory.pendingDelete = true;
                return;
            }
            releaseSegmentLocked(shmid, shmemory);
        }
    }

    /**
     * Releases all segments unconditionally. Caller MUST ensure all X11 and SHM consumers have
     * already exited before invoking this method.
     */
    public void deleteAllAfterConsumersStopped() {
        synchronized (shmemories) {
            for (int i = shmemories.size() - 1; i >= 0; i--) {
                int shmid = shmemories.keyAt(i);
                SHMemory shmemory = shmemories.valueAt(i);
                shmemory.attachCount = 0;
                releaseSegmentLocked(shmid, shmemory);
            }
        }
    }

    public void deleteAll() {
        deleteAllAfterConsumersStopped();
    }

    public ByteBuffer attach(int shmid) {
        synchronized (shmemories) {
            SHMemory shmemory = shmemories.get(shmid);
            if (shmemory != null && shmemory.fd != -1) {
                if (shmemory.data == null) {
                    shmemory.data = mapSHMSegment(shmemory.fd, shmemory.size, 0, false);
                }
                if (shmemory.data != null) {
                    shmemory.attachCount++;
                }
                return shmemory.data;
            }
            return null;
        }
    }

    public void detach(ByteBuffer data) {
        if (data == null) return;
        synchronized (shmemories) {
            for (int i = 0; i < shmemories.size(); i++) {
                int shmid = shmemories.keyAt(i);
                SHMemory shmemory = shmemories.valueAt(i);
                if (shmemory.data == data) {
                    shmemory.attachCount = Math.max(0, shmemory.attachCount - 1);
                    if (shmemory.attachCount == 0) {
                        unmapSHMSegment(shmemory.data, shmemory.size);
                        shmemory.data = null;
                        if (shmemory.pendingDelete) {
                            releaseSegmentLocked(shmid, shmemory);
                        }
                    }
                    break;
                }
            }
        }
    }

    private void releaseSegmentLocked(int shmid, SHMemory shmemory) {
        if (shmemory.data != null) {
            unmapSHMSegment(shmemory.data, shmemory.size);
            shmemory.data = null;
        }
        if (shmemory.sharedMemoryOwner != null) {
            closeSharedMemoryQuietly(shmemory.sharedMemoryOwner);
            shmemory.sharedMemoryOwner = null;
            shmemory.fd = -1;
        } else if (shmemory.fd != -1) {
            XConnectorEpoll.closeFd(shmemory.fd);
            shmemory.fd = -1;
        }
        shmemories.remove(shmid);
    }

    private static SharedMemory createSharedMemoryOwner(String name, int size) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                return SharedMemory.create(name, size);
            }
        }
        catch (ErrnoException e) {}
        return null;
    }

    private static int getSharedMemoryFd(SharedMemory sharedMemory) {
        try {
            Method method = sharedMemory.getClass().getMethod("getFd");
            Object ret = method.invoke(sharedMemory);
            if (ret instanceof Integer) return (Integer) ret;
        }
        catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {}
        return -1;
    }

    private static void closeSharedMemoryQuietly(SharedMemory sharedMemory) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && sharedMemory != null) {
            try {
                sharedMemory.close();
            }
            catch (Throwable ignored) {}
        }
    }

    public static native int createMemoryFd(String name, int size);

    private static native int ashmemCreateRegion(int index, long size);

    public static native ByteBuffer mapSHMSegment(int fd, long size, int offset, boolean readonly);

    public static native void unmapSHMSegment(ByteBuffer data, long size);
}
