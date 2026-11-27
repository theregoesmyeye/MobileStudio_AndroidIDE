# MobileStudio Analytics — Firebase Functions Deployment Guide

## Overview

The `mobileStudioAnalyticsDelete` function is a serverless function that receives a "Delete Analytics Data" request from the Android app and deletes that user's events in PostHog.

## Required Firebase Secrets

The following 3 secrets must be set in the Firebase project. They must not be included in the APK or source code.

| Secret | Description | Example |
|--------|------|------|
| `POSTHOG_PERSONAL_API_KEY` | PostHog personal API key (scope: person:write) | `phc_xxx...` |
| `POSTHOG_PROJECT_ID` | PostHog project ID (numeric) | `123456` |
| `ANALYTICS_SHARED_TOKEN` | Shared token for app authentication | Arbitrary string |

## Firestore Collections (Auto-Created)

The following collections are auto-created in Firestore when the function runs:

| Collection | Purpose | TTL |
|--------|------|-----|
| `analytics_rate_limits` | Per-user request limiting | 60-second window |
| `analytics_idempotency` | Prevent duplicate delete requests | 300 seconds |

## Deployment Commands

```bash
cd /home/limsemin/Projects/MobileStudio/firebase/functions

# 1. Install dependencies
npm install

# 2. Log in to Firebase
firebase login

# 3. Set secrets (once per project)
firebase functions:config:set \
  posthog.personal_api_key="phc_xxx..." \
  posthog.project_id="123456" \
  analytics.shared_token="your-shared-token"

# 4. Deploy the function
firebase deploy --only functions:mobileStudioAnalyticsDelete
```

## Post-Deployment Manual Steps

### 3.1 Connect App Settings

The deployed Firebase Function URL must be saved in the Android app's `mobilestudio_settings` SharedPreferences.

To use `Settings → Privacy → Analytics Preferences → Delete Analytics Data` in the app, the following prefs keys must be set:

| Preference Key | Value | How to Set |
|----------------|-----|-----------|
| `analytics_delete_url` | `https://<region>-<project-id>.cloudfunctions.net/mobileStudioAnalyticsDelete` | Admin console or code |
| `analytics_delete_token` | `<ANALYTICS_SHARED_TOKEN value>` | Admin console or code |

### 3.2 PostHog Project Settings

In the PostHog Cloud project, confirm the following:

- Project API key: `phc_oZR4vEy7BhXdRgDsyzQaLm9E3HzGvZSs2wqEZznqsQgC` (Production) or a test project key
- Personal API key: Create in PostHog account settings; `person:write` scope required
- Project ID: Check on the PostHog project settings page

## Security Considerations

1. **No admin key included**: `POSTHOG_PERSONAL_API_KEY` is stored only in the Firebase Secret and is not included in the Android APK.
2. **App authentication**: App calls are authenticated with `ANALYTICS_SHARED_TOKEN`. This token is not hardcoded in the APK; it is stored in the Firebase Secret. The app reads it from prefs and passes it in the Authorization header.
3. **Rate Limiting**: Limited to 5 requests per user per 60 seconds (Firestore-based, persists after cold starts)
4. **Idempotency**: A duplicate request for the same distinctId within 300 seconds returns 409 Conflict (Firestore-based)
5. **HTTPS enforced**: The Android app verifies that the endpoint starts with `https://`
6. **Log security**: API key or token values are not written to server logs

## If Deployment Fails, Check

- Firebase CLI version: `firebase --version` (v12 or later recommended)
- Firebase project selection: `firebase use --add`
- Whether the Firestore database is enabled (Rate Limiting/Idempotency do not work without Firestore)
