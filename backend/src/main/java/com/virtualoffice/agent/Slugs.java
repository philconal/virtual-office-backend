package com.virtualoffice.agent;

import java.text.Normalizer;
import java.util.Set;

public final class Slugs {
    private Slugs() { }

    public static String of(String name, Set<String> taken) {
        String base = Normalizer.normalize(name.replace('đ', 'd').replace('Đ', 'D'), Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (base.length() > 36) base = base.substring(0, 36).replaceAll("-$", "");
        if (base.isEmpty()) base = "agent";
        String slug = base;
        for (int n = 2; taken.contains(slug); n++) slug = base + "-" + n;
        return slug;
    }
}
