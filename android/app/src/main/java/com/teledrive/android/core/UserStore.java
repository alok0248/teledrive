package com.teledrive.android.core;

import java.util.List;

/** Lookup used by the FTP and SMB servers to authenticate accounts. */
public interface UserStore {
    /** Finds a user by name (case-insensitive), or null. */
    ShareUser find(String username);

    List<ShareUser> all();
}
