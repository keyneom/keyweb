package app.keyweb.sharing

import com.keyneom.synckit.core.Authorization
import com.keyneom.synckit.sharing.SharedBackupTransport
import com.keyneom.synckit.sharing.SharedDatasetFile
import com.keyneom.synckit.stores.ListAccessibleSyncKitDatasetsOptions
import com.keyneom.synckit.stores.listAccessibleSyncKitDatasets

/**
 * Every keyring file this account can open, whoever's folder it is in.
 *
 * sync-kit looks for a file it has no record of in one folder, your own. A
 * keyring somebody shared with you is in theirs. The phone that joined wrote
 * down which file it was, so it never had to look; a new phone has only the
 * keyring's id, looked in the wrong folder, and was told there was no such
 * file. The keyring came back with its name and nothing in it.
 *
 * Google already knows the answer. Picking the file once, on any device, lets
 * Keyweb open it for that account from then on, so all it takes is asking.
 */
internal class ReachableFiles(
    private val inner: SharedBackupTransport,
    private val everything: suspend () -> List<SharedDatasetFile>,
) : SharedBackupTransport by inner {

    override suspend fun listDatasets(): List<SharedDatasetFile> =
        withFilesOfOthers(inner.listDatasets(), everything())
}

/**
 * Your own files, then the ones only somebody else's folder has.
 *
 * Yours win, and the index is only ever yours: a file from somebody else must
 * not be able to stand in for something of your own by using its name. Two
 * files from elsewhere claiming to be the same keyring are both left out,
 * because there is no telling which is real, and the keyring is reported as
 * not here instead of being filled from the wrong one.
 */
internal fun withFilesOfOthers(
    own: List<SharedDatasetFile>,
    everything: List<SharedDatasetFile>,
): List<SharedDatasetFile> {
    val mine = own.mapTo(mutableSetOf(INDEX_DATASET_ID)) { it.datasetId }
    return own + everything
        .filter { it.datasetId !in mine }
        .distinctBy { it.fileId }
        .groupBy { it.datasetId }
        .values.mapNotNull { it.singleOrNull() }
}

/** What Google says this account has let Keyweb open. */
internal suspend fun everyReachableFile(authorization: Authorization): List<SharedDatasetFile> =
    listAccessibleSyncKitDatasets(ListAccessibleSyncKitDatasetsOptions(KEYWEB_APP_ID, authorization))
        .map { SharedDatasetFile(it.datasetId, it.fileId, it.name, it.canEdit) }
