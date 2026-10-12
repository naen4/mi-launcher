// SPDX-License-Identifier: GPL-3.0-or-later
package dev.victorialauncher.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.drawable.Drawable
import org.xmlpull.v1.XmlPullParser

class IconPackRepository(private val context: Context) {

    data class IconPackInfo(val packageName: String, val label: String)

    private val discoveryIntents = listOf(
        "com.novalauncher.THEME",
        "org.adw.launcher.THEMES",
        "org.adw.launcher.icons.ACTION_PICK_ICON",
        "org.adw.ActivityStarter.THEMES",
        "com.anddoes.launcher.THEME",
        "com.teslacoilsw.launcher.THEME",
        "com.gau.go.launcherex.theme",
        "com.fede.launcher.THEME_ICONPACK",
        "com.dlto.atom.launcher.THEME",
        "ginlemon.smartlauncher.THEMES",
        "com.lge.launcher2.THEME",
        "net.oneplus.launcher.icons.ACTION_PICK_ICON",
        "com.android.launcher3.THEME",
        "app.lawnchair.icons.THEMED_ICON",
    )

    @Volatile
    private var cachedPacks: List<IconPackInfo>? = null

    /** Lo último que se encontró, sin volver a buscar (vacío si aún no se ha buscado). */
    fun cachedIconPacks(): List<IconPackInfo> = cachedPacks ?: emptyList()

    /**
     * Paquetes de iconos instalados. Primero por las acciones que declaran los packs; luego,
     * como respaldo, cualquier app que traiga un `appfilter.xml` — así aparece también un
     * pack hecho a mano que no declare ninguna de esas acciones. Es lento (mira cada app),
     * así que se llama fuera del hilo principal y el resultado se guarda.
     */
    fun getInstalledIconPacks(): List<IconPackInfo> {
        val pm = context.packageManager
        val packs = LinkedHashMap<String, IconPackInfo>()
        for (action in discoveryIntents) {
            @Suppress("DEPRECATION")
            val resolveInfos = runCatching { pm.queryIntentActivities(Intent(action), 0) }
                .getOrDefault(emptyList())
            for (ri in resolveInfos) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (!packs.containsKey(pkg)) {
                    packs[pkg] = IconPackInfo(pkg, ri.loadLabel(pm)?.toString() ?: pkg)
                }
            }
        }
        @Suppress("DEPRECATION")
        val installed = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        for (ai in installed) {
            val pkg = ai.packageName
            if (pkg in packs || pkg == context.packageName) continue
            if ((ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) continue
            val hasAppFilter = runCatching {
                val res = pm.getResourcesForApplication(ai)
                res.getIdentifier("appfilter", "xml", pkg) != 0
            }.getOrDefault(false)
            if (hasAppFilter) {
                packs[pkg] = IconPackInfo(pkg, ai.loadLabel(pm)?.toString() ?: pkg)
            }
        }
        return packs.values.sortedBy { it.label.lowercase() }.also { cachedPacks = it }
    }

    /**
     * The parsed pack, held as one immutable value.
     *
     * This used to be three separate fields assigned one after another. `warmIconCache` runs
     * on a background dispatcher while the UI thread resolves icons, so a reader could see
     * the new package name while the map was still the previous pack's — and every icon then
     * silently fell back to the default. One volatile write of one object can't tear.
     */
    private class PackCache(
        val packPackage: String,
        val map: Map<String, String>,
        val resources: Resources?,
    )

    @Volatile
    private var cache: PackCache? = null

    private fun load(packPackage: String): PackCache {
        cache?.takeIf { it.packPackage == packPackage }?.let { return it }
        val pm = context.packageManager
        val map = mutableMapOf<String, String>()
        var res: Resources? = null
        try {
            res = pm.getResourcesForApplication(packPackage)
            val xmlResId = res.getIdentifier("appfilter", "xml", packPackage)
            if (xmlResId != 0) {
                val parser = res.getXml(xmlResId)
                var eventType = parser.eventType
                while (eventType != XmlPullParser.END_DOCUMENT) {
                    if (eventType == XmlPullParser.START_TAG && parser.name == "item") {
                        val component = parser.getAttributeValue(null, "component")
                        val drawable = parser.getAttributeValue(null, "drawable")
                        if (component != null && drawable != null) {
                            val key = component
                                .removePrefix("ComponentInfo{")
                                .removeSuffix("}")
                            map[key] = drawable
                        }
                    }
                    eventType = parser.next()
                }
            }
        } catch (e: Exception) {
            // Malformed or unreadable icon pack; fall back to default icons for everything.
        }
        return PackCache(packPackage, map, res).also { cache = it }
    }

    /**
     * Every drawable the pack offers, for the manual "pick an icon" grid. Packs list these in
     * `drawable.xml`; when that's missing we fall back to the distinct drawables named by
     * `appfilter.xml`.
     *
     * Parsed once per pack and kept: a pack ships thousands of names and reading the index is
     * long enough to stall a frame every time the grid was reopened.
     */
    private val packIconNames = mutableMapOf<String, List<String>>()

    fun getPackIcons(packPackage: String): List<String> = packIconNames.getOrPut(packPackage) {
        readPackIcons(packPackage)
    }

    private fun readPackIcons(packPackage: String): List<String> {
        val names = LinkedHashSet<String>()
        try {
            val res = context.packageManager.getResourcesForApplication(packPackage)
            val drawableXml = res.getIdentifier("drawable", "xml", packPackage)
            if (drawableXml != 0) {
                val parser = res.getXml(drawableXml)
                var eventType = parser.eventType
                while (eventType != XmlPullParser.END_DOCUMENT) {
                    if (eventType == XmlPullParser.START_TAG && parser.name == "item") {
                        parser.getAttributeValue(null, "drawable")?.let { names += it }
                    }
                    eventType = parser.next()
                }
            }
            if (names.isEmpty()) {
                names += load(packPackage).map.values
            }
        } catch (e: Exception) {
            // Unreadable pack; return whatever we managed to collect.
        }
        return names.toList()
    }

    fun loadPackDrawable(packPackage: String, drawableName: String): Drawable? {
        return try {
            val res = context.packageManager.getResourcesForApplication(packPackage)
            val resId = res.getIdentifier(drawableName, "drawable", packPackage)
            if (resId == 0) null else res.getDrawable(resId, null)
        } catch (e: Exception) {
            null
        }
    }

    fun getIcon(packPackage: String?, componentName: ComponentName, fallback: () -> Drawable): Drawable {
        if (packPackage.isNullOrEmpty()) return fallback()
        return try {
            val pack = load(packPackage)
            val drawableName = pack.map[componentName.flattenToString()] ?: return fallback()
            val res = pack.resources ?: return fallback()
            val resId = res.getIdentifier(drawableName, "drawable", packPackage)
            if (resId == 0) return fallback()
            res.getDrawable(resId, null) ?: fallback()
        } catch (e: Exception) {
            fallback()
        }
    }
}