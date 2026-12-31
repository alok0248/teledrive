package com.teledrive.android.core;

import java.util.ArrayList;
import java.util.List;

/** In-memory UserStore (used by the app config and by the tests). */
public class SimpleUserStore implements UserStore {

    private final List<ShareUser> users;

    public SimpleUserStore(List<ShareUser> users) {
        this.users = new ArrayList<>(users);
    }

    @Override
    public ShareUser find(String username) {
        if (username == null) return null;
        String name = username.trim();
        for (ShareUser u : users) if (u.username.equalsIgnoreCase(name)) return u;
        return null;
    }

    @Override
    public List<ShareUser> all() {
        return new ArrayList<>(users);
    }
}
