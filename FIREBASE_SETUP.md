# Firebase cloud backup setup

The app keeps Room as its local database. Firebase Cloud Firestore is an optional backup for receipt details; receipt images remain on the phone. The app uses Firebase Anonymous Authentication, so the user does not need to sign in.

## Connect a Firebase project

1. In the Firebase Console, create a project and add an Android app with package name `com.example.gcashscanner`.
2. Download `google-services.json` and put it in this project's `app` folder (`app/google-services.json`). The Gradle plugin is applied only when that file exists.
3. In Firebase Authentication, enable the **Anonymous** sign-in provider.
4. Create a **Cloud Firestore** database.
5. Publish the rules from this project's `firestore.rules` in **Firestore → Rules**.
6. Sync Gradle, then rebuild and run the app. Open **Settings → Firebase cloud backup → Sync now**.

When the app starts, it merges cloud receipts into Room and uploads local receipts. New saved receipts are uploaded automatically. Cloud documents are kept under the anonymous Firebase user's UID, so this is a backup for this app installation. To restore or sync between phones, the app needs a permanent account sign-in/linking flow.

The cloud copy includes references, amount in centavos, recipient name/number, receipt date/time, cash-out fee/payment method, and the local save timestamp. It does not upload the receipt image. Firebase project setup and enabling Firestore rules are required before any cloud sync can work.
