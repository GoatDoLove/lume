package lume.app.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import lume.app.R

/** A permissão de leitura vale só para este vídeo e só para o app escolhido. */
fun shareIntent(uri: Uri): Intent = Intent.createChooser(
    Intent(Intent.ACTION_SEND)
        .setType("video/mp4")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        .apply { clipData = ClipData.newRawUri(null, uri) },
    null,
)

fun share(context: Context, uri: Uri) = open(context, shareIntent(uri))

fun openOther(context: Context, uri: Uri) = open(
    context,
    Intent.createChooser(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null),
)

private fun open(context: Context, intent: Intent) = try {
    context.startActivity(intent)
} catch (e: ActivityNotFoundException) {
    Toast.makeText(context, R.string.library_no_app, Toast.LENGTH_LONG).show()
}
