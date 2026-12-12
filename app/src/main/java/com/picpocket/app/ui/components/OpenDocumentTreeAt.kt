package com.picpocket.app.ui.components

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContract

/**
 * Opens the SAF tree picker pre-navigated to [input] when the provider
 * supports it (API 26+). Used to re-grant a folder the app already knows.
 */
class OpenDocumentTreeAt : ActivityResultContract<Uri?, Uri?>() {

    override fun createIntent(context: Context, input: Uri?): Intent {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        intent.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
        )
        if (input != null) {
            // EXTRA_INITIAL_URI wants a document URI. A tree URI is ignored and
            // the picker falls back to its last location, which can be a
            // different folder (for example the sync folder).
            val initial = runCatching {
                if (input.pathSegments.firstOrNull() == "tree") {
                    DocumentsContract.buildDocumentUriUsingTree(
                        input,
                        DocumentsContract.getTreeDocumentId(input),
                    )
                } else {
                    input
                }
            }.getOrNull()
            if (initial != null) {
                intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial)
            }
        }
        return intent
    }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        if (resultCode == Activity.RESULT_OK) intent?.data else null
}
