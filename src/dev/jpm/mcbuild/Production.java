package dev.jpm.mcbuild;

import net.fabricmc.tinyremapper.IMappingProvider;

import java.util.Map;

/**
 * What a platform expects of the jars it loads.
 *
 * @param names    from the names a mod is compiled with to those the platform runs with, or null when they are the same
 * @param manifest the attributes that tell the platform about it, and mc-build that a jar has them already
 * @param mixins   whether the manifest has to name the Mixin configurations, as nothing else does
 */
record Production(IMappingProvider names, Map<String, String> manifest, boolean mixins) {
    static final Production SAME = new Production(null, Map.of(), false);
}
