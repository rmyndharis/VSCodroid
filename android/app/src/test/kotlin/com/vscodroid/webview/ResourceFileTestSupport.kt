package com.vscodroid.webview

import io.mockk.every
import io.mockk.mockkStatic
import java.io.File
import java.io.FileInputStream

/** Rules that publish nothing and refuse nothing, for a client built for something else. */
internal fun noResourceRules() = ResourceRules { emptyList<String>() to emptyList() }

/**
 * Every directory an install could be asked to serve as a whole: the fixed roots and the two places a
 * workspace normally lives.
 *
 * The app serves only the first two as roots; the workspace is the folder the URL names and the members
 * the page publishes (`workspaceResourceRootsInForce`). This is the set the overlap rule is tried on, by
 * the filter that gives [staticResourceRoots] its answer, so that a `projects` folder or a device-folder
 * copy that holds a link to a credential is shown to be refused as a candidate whatever it is asked as.
 */
internal fun wholeFolderRootCandidates(
    context: android.content.Context,
    sensitive: List<String> = sensitiveLocations(context),
): List<String> = filterPublishedRoots(
    context,
    listOf(
        com.vscodroid.util.Environment.getServerDir(context),
        com.vscodroid.util.Environment.getExtensionsDir(context),
        com.vscodroid.util.Environment.getProjectsDir(context),
        com.vscodroid.util.Environment.getSafMirrorsDir(context),
    ),
    sensitive,
)

internal fun mockResourceFileOpening() {
    // Android descriptor handling is exercised by ResourceFileOnDeviceTest.
    mockkStatic(::openResourceFile)
    every { openResourceFile(any(), any()) } answers { FileInputStream(firstArg<File>()) }
}
