package app.ouvira

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The track as it is allowed right now, read again from its profile. External work is never
 * available to a protected profile, even after the guardian opens the local editor.
 */
internal suspend fun Ouvira.metadataRow(owner:ProfileLibrary,id:String,external:Boolean):Song? =
    withContext(Dispatchers.IO) {
        if(owner!==profiles.active || external && FamilyGate.isProtected(this@metadataRow,owner.id))
            return@withContext null
        val row=owner.db.dao().find(id) ?: return@withContext null
        row.takeIf { owner===profiles.active && !it.hidden && !it.trashed && permits(it) }
    }

/**
 * Saves a reviewed cover as a custom picture of this profile, so LibraryFiles.restoreCover can
 * undo it. Returns false when the profile, the access or the track changed since the review.
 */
internal suspend fun Ouvira.applyMetadataCover(owner:ProfileLibrary,expected:Song,image:ByteArray):Boolean =
    withContext(Dispatchers.IO) {
        val row=metadataRow(owner,expected.id,external=true) ?: return@withContext false
        if(row.revision!=expected.revision || row.art!=expected.art) return@withContext false
        val temp=File.createTempFile("capa-",".img",cacheDir)
        try {
            temp.writeBytes(image)
            owner.files.chooseCover(row.id,Uri.fromFile(temp))
            true
        } finally { temp.delete() }
    }
