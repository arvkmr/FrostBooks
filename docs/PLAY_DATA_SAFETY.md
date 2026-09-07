# FrostBooks Google Play Data Safety answers

Prepared for package `com.krossreg.frostbooksplayer` on July 22, 2026. These answers match the behavior and privacy policy in this source tree. Re-audit them whenever a network SDK or data flow changes.

Official references:

- [Google Play Data Safety form guidance](https://support.google.com/googleplay/android-developer/answer/10787469?hl=en)
- [Google Play User Data policy](https://support.google.com/googleplay/android-developer/answer/10144311?hl=en)
- [Google Cast SDK Data Safety disclosure](https://developers.google.com/cast/docs/android_sender/data_disclosure)

## 1. Data collection and security

Enter these answers in **Policy and programs → App content → Data safety**:

| Play Console question | Answer |
|---|---|
| Does your app collect or share any of the required user data types? | **Yes** |
| Is all of the user data collected by your app encrypted in transit? | **Yes** for every data type declared below. Internet requests use HTTPS. See the casting exception note below. |
| Do you provide a way for users to request that their data is deleted? | **No** for off-device data. FrostBooks has no developer account/server to receive deletion requests. The in-app reset deletes all on-device app data; users must use each connected service's controls for data already held by that service. |
| Has the app been independently reviewed against a global security standard? | **No** |

Do **not** claim that the app collects no data. Google defines collection as transmission off the device, including transmission by SDKs and controlled WebViews.

## 2. Data types to select

### App activity → App interactions

Select **Collected**, not shared.

| Question | Answer |
|---|---|
| Processed ephemerally? | **No** |
| Required or optional? | **Required** |
| Purpose | **Analytics** |

Reason: the Google Cast Sender SDK automatically sends encrypted, anonymized device/app metadata plus Cast discovery and session interaction events to Google's logging service for aggregate product performance and diagnostics. Google's current SDK disclosure says it does not share this data with third parties and does not include identifiers traceable to a specific user.

### App activity → In-app search history

Select **Collected** and **Shared**.

| Question | Answer |
|---|---|
| Processed ephemerally? | **No** — FrostBooks does not control provider log retention. |
| Required or optional? | **Required** — visible author tiles can automatically request portraits; manual cover replacement also uses this flow. |
| Purpose | **App functionality** |

Reason: book titles, author names, and sometimes known titles are sent in artwork/author searches to DuckDuckGo, Open Library, Wikipedia/Wikimedia, and selected image hosts. FrostBooks adds no app account identifier.

### App activity → Other actions

Select **Collected** and **Shared**.

| Question | Answer |
|---|---|
| Processed ephemerally? | **No** |
| Required or optional? | **Optional** |
| Purpose | **App functionality** |

Reason: when a user connects Goodreads or StoryGraph, FrostBooks sends content type, book title, author, reading status, progress percentage, and completion date to the selected service. The app works without either connection.

### Personal info → User IDs

Select **Collected** and **Shared**.

| Question | Answer |
|---|---|
| Processed ephemerally? | **No** |
| Required or optional? | **Optional** |
| Purpose | **App functionality** and **Account management** |

Reason: optional Goodreads/StoryGraph sessions use a provider-issued browser session cookie that identifies the signed-in provider account. Credentials are entered on and submitted directly to the provider; FrostBooks does not read or store the password.

### Financial info → Purchase history

Select **Collected**, not shared.

| Question | Answer |
|---|---|
| Processed ephemerally? | **Yes** — purchase objects/tokens are processed in memory and are not stored by FrostBooks or sent to a developer server. |
| Required or optional? | **Optional** |
| Purpose | **App functionality** and **Fraud prevention, security, and compliance** |

Reason: Google Play Billing returns owned-product and purchase-status information to unlock entitlements, and FrostBooks sends an acknowledgement to Google Play. Do **not** select **User payment info**: Google Play collects card/bank details directly and FrostBooks never accesses them.

## 3. Data types not selected, with rationale

Keep these notes with the release record in case Play review asks for clarification:

- **Audiobooks, ebooks, voice samples, cloned voices, narration text, bookmarks, statistics, and local library metadata:** on-device only unless one of the specific optional transfers above applies. A local-book upload to the user's own Audiobookshelf server occurs only after the user selects both the source and server destination, so treat it as a user-initiated transfer rather than developer collection or sharing.
- **Local-network casting:** audio, synthesized narration, artwork, and playback metadata are sent directly to the Google Cast or Sonos device the user explicitly selects. Treat this as Google's user-initiated-transfer sharing exception rather than selecting Audio files, Photos, or Files and docs. The privacy policy still discloses that FrostBooks' receiver-compatible local media stream may use HTTP and should be used only on a trusted network.
- **Downloaded TTS assets:** FrostBooks requests model and public voice files from Hugging Face. It does not send book text, library metadata, voice samples, or cloned models with that request. Routine IP routing data is disclosed in the privacy policy; FrostBooks does not use it to infer location or identify a device, so do not select Location or Device or other IDs for this flow.
- **Payment details:** handled directly by Google Play and never visible to FrostBooks. Only Purchase history is selected.
- **WebView open-web login pages:** passwords are submitted directly to Goodreads/StoryGraph. The app-controlled background use of the resulting session and reading data is already declared above.
- **Analytics, ads, crash reporting, contacts, messages, health data, location permissions, camera, and microphone:** FrostBooks includes none of these collection flows in this release.

## 4. Matching privacy-policy submission

Upload [`app/src/main/assets/privacy_policy.html`](../app/src/main/assets/privacy_policy.html) to a public HTTPS URL that:

- is reachable without sign-in or geographic restriction;
- is HTML, not a PDF;
- cannot be edited by visitors; and
- remains live while the app is distributed.

Paste that public URL into Play Console's **Privacy policy** field. The app's Settings screen displays the same HTML file locally under **Privacy policy**.

Before submission, replace or confirm the developer contact in the HTML if the Google Play developer account uses a different public support channel.
