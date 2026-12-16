package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Tag

private const val LATEST_SUFFIX = ":latest"

/**
 * [location] as the user named it, with `:latest` added when it names a registry or `docker-daemon:` image by neither a
 * tag nor a digest: both default to `latest`, and every view, summary and receipt shows the tag that was picked
 * (`cmdjulian/mopy` reads `cmdjulian/mopy:latest`, `docker-daemon:alpine` reads `docker-daemon:alpine:latest`).
 *
 * A digest stays a digest, and `oci:` layouts, `dir:` images and archives, which have no default tag, are returned
 * unchanged, as is anything that does not parse as a location.
 */
internal fun displayLocation(location: String): String {
    val reference = when (val parsed = runCatching { parseImageLocation(location) }.getOrNull()) {
        is ImageLocation.RegistryRefLoc -> parsed.reference
        is ImageLocation.DockerDaemonLoc -> parsed.reference
        else -> return location
    }
    return if (namesDefaultTag(location, reference)) location + LATEST_SUFFIX else location
}

/** Whether [reference], parsed from [location], has the `latest` tag only because [location] names neither a tag nor a digest. */
private fun namesDefaultTag(location: String, reference: ImageReference): Boolean =
    reference.digest == null && reference.tag == Tag.LATEST && !location.endsWith(LATEST_SUFFIX)
