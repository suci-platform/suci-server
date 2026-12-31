// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shell;

import com.ash.suci.core.identity.UserProfile;
import java.util.List;

/**
 * Everything the page chrome draws for one person, as plain data (Drishti's shell model). A separator item has {@code separator} true.
 * {@code demo} (S18): the installation runs under the demo mark, and the console shows {@code demoLabel} on every page and every export.
 */
public record ShellModel(UserProfile user, boolean admin, List<Menu> menus, List<Tile> tiles, boolean demo, String demoLabel) {

    public ShellModel(UserProfile user, boolean admin, List<Menu> menus, List<Tile> tiles) {
        this(user, admin, menus, tiles, false, null);
    }

    public record Menu(String label, List<Item> items) {
    }

    /** {@code planned}: the sprint that builds this page (null: it is built). */
    public record Item(String href, String icon, String label, String note, boolean separator, String planned) {
        static final Item SEPARATOR = new Item(null, null, null, null, true, null);
    }

    public record Tile(String href, String icon, String title, String text, String planned) {
    }
}
