package space.linuxct.nothing.icongen

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Xml
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException

/** Same ordered inputs as AAPT, except for the intentionally unique manifest version. */
internal class PackContents(
    manifest: String,
    val appfilter: String,
    val values: String,
    val splits: String,
    val images: List<Image>,
) {
    class Image(val path: String, val source: File, val digest: String)

    // Component case, package defaults and drawable bindings are preserved by the exact appfilter.
    // The paths bind each verified PNG to its component and day/night configuration.
    val index: String = run {
        val digest = MessageDigest.getInstance("SHA-256")
        fun field(value: String) {
            digest.update(value.toByteArray())
            digest.update(0.toByte()) // Neither XML nor resource paths nor hex digests contain NUL.
        }
        field(manifest)
        field(appfilter)
        field(values)
        field(splits)
        for (image in images) {
            field(image.path)
            field(image.digest)
        }
        "v1:" + Base64.encodeToString(digest.digest(), Base64.NO_WRAP)
    }

    companion object {
        const val INDEX = "res/raw/icongen_pack_index.txt"
    }
}

/** Never consult iconpack.apk or the pending install: either may be newer than the live pack. */
internal object InstalledPack {
    private const val PACKAGE = IconPackAssembler.PACKAGE_NAME

    @Suppress("DEPRECATION")
    fun matchingVersion(context: Context, contents: PackContents, cancellation: BuildCoordinator.Cancellation): Long? {
        cancellation.checkpoint()
        val pm = context.packageManager
        try {
            val info = pm.getPackageInfo(PACKAGE, PackageManager.GET_ACTIVITIES)
            val app = info.applicationInfo ?: return null
            val path = app.publicSourceDir ?: return null
            if (!app.splitSourceDirs.isNullOrEmpty() || !ApkSignerTool.matchesInstalled(context)) return null
            cancellation.checkpoint()
            val matches = ZipFile(path).use { apk ->
                val entry = apk.getEntry(PackContents.INDEX)
                if (entry == null) {
                    matchesLegacy(context, info, apk, contents, cancellation)
                } else {
                    entry.size == contents.index.length.toLong() &&
                        apk.getInputStream(entry).bufferedReader().use { it.readText() } == contents.index
                }
            }
            if (!matches) return null
            cancellation.checkpoint()
            val current = pm.getPackageInfo(PACKAGE, 0)
            return info.longVersionCode.takeIf {
                current.longVersionCode == it && current.lastUpdateTime == info.lastUpdateTime &&
                    current.applicationInfo?.publicSourceDir == path
            }
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        } catch (_: Resources.NotFoundException) {
            return null
        } catch (_: SecurityException) {
            return null
        } catch (_: IOException) {
            return null
        } catch (_: XmlPullParserException) {
            return null
        }
    }

    /** Pre-index packs: verify the signed APK itself once. AAPT may have losslessly crunched its PNGs. */
    internal fun matchesLegacy(
        context: Context,
        info: PackageInfo,
        apk: ZipFile,
        contents: PackContents,
        cancellation: BuildCoordinator.Cancellation,
    ): Boolean {
        val app = info.applicationInfo ?: return false
        if (app.flags and ApplicationInfo.FLAG_HAS_CODE != 0 || app.minSdkVersion != IconPackAssembler.MIN_SDK ||
            app.targetSdkVersion != IconPackAssembler.TARGET_SDK ||
            info.activities?.singleOrNull()?.name != "$PACKAGE.IconPackThemeActivity") return false
        val resources = context.packageManager.getResourcesForApplication(app)
        if (resources.getString(app.labelRes) != context.getString(R.string.icon_pack_name) ||
            app.icon != resources.getIdentifier("ic_launcher", "mipmap", PACKAGE)) return false
        val filter = resources.getIdentifier("appfilter", "xml", PACKAGE)
        val refs = resources.obtainTypedArray(resources.getIdentifier("appfilter", "array", PACKAGE))
        try {
            if (refs.length() != 1 || refs.getResourceId(0, 0) != filter) return false
        } finally { refs.recycle() }
        if (!sameXml(resources, filter, contents.appfilter) ||
            !sameXml(resources, resources.getIdentifier("splits", "xml", PACKAGE), contents.splits)) return false

        cancellation.checkpoint()
        val verified = context.getSharedPreferences("legacy_pack", Context.MODE_PRIVATE)
        val comparison = AaptResourceCache.digest(File(apk.name)) + contents.index
        if (verified.getString("verified", null) == comparison) return true
        // AAPT can append implied SDK levels (night-v8, nodpi-v4). Neither variant may fall back
        // to the other, so compare explicit files instead of configuration-dependent lookups.
        val expected = contents.images.associateByTo(HashMap<String, PackContents.Image>()) { it.path }
        val impliedSdk = Regex("-v[0-9]+/")
        for (entry in apk.entries()) {
            if (!entry.name.endsWith(".png")) continue
            cancellation.checkpoint()
            val image = expected.remove(entry.name.replace(impliedSdk, "/")) ?: return false
            val installed = apk.getInputStream(entry).use { BitmapFactory.decodeStream(it) } ?: return false
            try {
                val candidate = BitmapFactory.decodeFile(image.source.path) ?: return false
                try {
                    if (!candidate.sameAs(installed)) return false
                } finally { candidate.recycle() }
            } finally { installed.recycle() }
        }
        if (expected.isNotEmpty()) return false
        cancellation.checkpoint()
        verified.edit().putString("verified", comparison).apply()
        return true
    }

    /** The generated mapping and split documents consist solely of elements and attributes. */
    private fun sameXml(resources: Resources, id: Int, source: String): Boolean {
        val expected = Xml.newPullParser().apply { setInput(source.reader()) }
        resources.getXml(id).use { actual ->
            while (true) {
                val event = expected.next()
                if (event == XmlPullParser.TEXT && expected.isWhitespace) continue
                if (actual.next() != event) return false
                if (event == XmlPullParser.END_DOCUMENT) break
                if (actual.name != expected.name) return false
                if (event != XmlPullParser.START_TAG) continue
                if (actual.attributeCount != expected.attributeCount) return false
                for (i in 0 until expected.attributeCount) {
                    if (actual.getAttributeValue(null, expected.getAttributeName(i)) != expected.getAttributeValue(i)) {
                        return false
                    }
                }
            }
        }
        return true
    }
}
