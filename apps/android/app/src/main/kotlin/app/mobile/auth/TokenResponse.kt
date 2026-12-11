package app.mobile.auth

import app.mobile.api.models.AuthAppleSignIn200Response

/**
 * The token pair every sign-in endpoint answers with (`accessToken`, `refreshToken`, `next`).
 *
 * The OpenAPI schema is shared by those operations without a component name, so the generator
 * names the Kotlin model after whichever operation sorts first: it was `AuthLogin200Response`
 * until the native GitHub/Apple routes arrived (#217) and is `AuthAppleSignIn200Response` now.
 * App code uses this alias, so the next rename is a one-line change here.
 */
typealias TokenResponse = AuthAppleSignIn200Response
