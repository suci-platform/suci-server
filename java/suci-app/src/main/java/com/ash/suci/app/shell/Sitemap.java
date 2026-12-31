// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.shell;

import com.ash.suci.core.identity.UserProfile;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The sitemap ({@code shell/sitemap.yaml}): menus and tiles with the power each needs. {@link #modelFor} keeps what one person may see:
 * empty menus disappear, separators never lead, trail or double.
 */
@Component
public class Sitemap {

    private final List<Map<String, Object>> menus;
    private final List<Map<String, Object>> tiles;
    /** S18: under the demo mark the items marked {@code demo: true} (the tour) are shown, and the model carries the mark. */
    private final boolean demo;

    public Sitemap() throws IOException {
        this(false);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public Sitemap(com.ash.suci.app.profile.DemoMark mark) throws IOException {
        this(mark.on());
    }

    @SuppressWarnings("unchecked")
    Sitemap(boolean demo) throws IOException {
        this.demo = demo;
        try (InputStream in = Sitemap.class.getResourceAsStream("/shell/sitemap.yaml")) {
            Map<String, Object> doc = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
            this.menus = (List<Map<String, Object>>) doc.get("menus");
            this.tiles = (List<Map<String, Object>>) doc.get("tiles");
        }
    }

    public ShellModel modelFor(UserProfile u) {
        List<ShellModel.Menu> out = new ArrayList<>();
        for (Map<String, Object> m : menus) {
            List<ShellModel.Item> items = new ArrayList<>();
            for (Object o : (List<?>) m.get("items")) {
                if ("-".equals(o)) {
                    if (!items.isEmpty() && !items.getLast().separator()) {
                        items.add(ShellModel.Item.SEPARATOR);
                    }
                } else if (o instanceof Map<?, ?> i && holds(u, i.get("requires")) && shown(i)) {
                    items.add(new ShellModel.Item(s(i, "href"), s(i, "icon"), s(i, "label"), s(i, "note"), false, planned(i)));
                }
            }
            if (!items.isEmpty() && items.getLast().separator()) {
                items.removeLast();
            }
            if (!items.isEmpty()) {
                out.add(new ShellModel.Menu(String.valueOf(m.get("label")), items));
            }
        }
        List<ShellModel.Tile> ts = tiles.stream().filter(t -> holds(u, t.get("requires")) && shown(t))
                .map(t -> new ShellModel.Tile(s(t, "href"), s(t, "icon"), s(t, "title"), s(t, "text"), planned(t))).toList();
        return new ShellModel(u, u.admin(), out, ts, demo, demo ? com.ash.suci.app.profile.DemoMark.LABEL : null);
    }

    /** An item marked {@code demo: true} exists only under the demo mark. */
    private boolean shown(Map<?, ?> item) {
        return demo || !Boolean.parseBoolean(String.valueOf(item.get("demo")));
    }

    /** {@code requires} is one power, or a list of which any one is enough. */
    static boolean holds(UserProfile u, Object power) {
        if (power == null || u.powers().contains("*")) {
            return true;
        }
        if (power instanceof List<?> any) {
            return any.stream().anyMatch(p -> u.powers().contains(String.valueOf(p)));
        }
        return u.powers().contains(String.valueOf(power));
    }

    private static String planned(Map<?, ?> m) {
        Object v = m.get("planned");
        return v == null || String.valueOf(v).isBlank() ? null : String.valueOf(v);
    }

    private static String s(Map<?, ?> m, String k) {
        Object v = m.get(k);
        return v == null ? "" : String.valueOf(v);
    }
}
