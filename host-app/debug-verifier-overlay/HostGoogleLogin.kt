package __PACKAGE__

import android.content.Context
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import java.security.MessageDigest
import java.util.UUID

internal suspend fun requestGoogleSession(context: Context, webClientId: String): (HostAuthClient) -> HostSession {
    val nonce = UUID.randomUUID().toString()
    val digest = MessageDigest.getInstance("SHA-256").digest(nonce.toByteArray())
        .joinToString("") { "%02x".format(it) }
    val option = GetSignInWithGoogleOption.Builder(webClientId).setNonce(digest).build()
    val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
    val credential = CredentialManager.create(context).getCredential(context, request).credential
    require(credential.type == GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL)
    val token = GoogleIdTokenCredential.createFrom(credential.data).idToken
    return { client -> client.signInGoogle(token, nonce) }
}

internal suspend fun clearGoogleSession(context: Context) {
    CredentialManager.create(context).clearCredentialState(ClearCredentialStateRequest())
}
