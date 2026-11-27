# MobileStudio Analytics — Integration Test Plan

## Test Environment

| Item | Value |
|------|-----|
| PostHog Host | `https://us.i.posthog.com` |
| PostHog Project API Key | `phc_oZR4vEy7BhXdRgDsyzQaLm9E3HzGvZSs2wqEZznqsQgC` |
| Test User | `test-user-integration-001` (use a separate test ID) |
| Test Data | Never use real user data |

## Test Case List

### TC-001: Android Full Build

| Step | Expected Result |
|------|----------|
| Run `./gradlew :app:assembleDebug` | BUILD SUCCESSFUL |
| APK generated | `app/build/outputs/apk/debug/app-debug.apk` exists |

**Result**: ✅ Passed (2026-11-23)

### TC-002: Firebase Functions Build

| Step | Expected Result |
|------|----------|
| `cd firebase/functions && npm install` | Dependencies installed |
| Syntax check of function code | No syntax errors |

**Result**: ⏳ Cannot deploy — no deploy permission; code review complete

### TC-003: PostHog Event Delivery Verification

| Step | Expected Result |
|------|----------|
| Send a test event to `POST https://us.i.posthog.com/batch` | HTTP 200 `{"status":"Ok"}` |
| Confirm event receipt in the PostHog project | Event is shown |

**Result**: ✅ Passed (verification complete)

```bash
curl -X POST "https://us.i.posthog.com/batch" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer phc_oZR4vEy7BhXdRgDsyzQaLm9E3HzGvZSs2wqEZznqsQgC" \
  -d '{"api_key":"phc_oZR4vEy7BhXdRgDsyzQaLm9E3HzGvZSs2wqEZznqsQgC","event":"mobile_studio_integration_test","distinct_id":"test-user-integration-001","properties":{"test_category":"BASIC"}}'
```

### TC-004: User Identification Verification

| Step | Expected Result |
|------|----------|
| Send a test event with `distinct_id` | Event is linked to that distinct_id in PostHog |
| Anonymous UUID-based identification | No personal identifiers used |

### TC-005: Delete API Call (After Firebase Deployment)

| Step | Expected Result |
|------|----------|
| `POST <function-url>/mobileStudioAnalyticsDelete` | HTTP 200 or 202 |
| `persons_queued_for_deletion > 0` | Registered in the deletion queue |
| Delete that distinct_id's events in PostHog | Events deleted (async, takes a few minutes) |

**Result**: ⏳ Firebase deployment required

### TC-006: Authentication Failure Handling

| Step | Expected Result |
|------|----------|
| Invalid Authorization header | HTTP 401 Unauthorized |
| Missing header (when a token is configured) | HTTP 401 Unauthorized |

### TC-007: Invalid Request Data Handling

| Step | Expected Result |
|------|----------|
| Missing `distinctId` | HTTP 400 |
| Invalid distinctId format | HTTP 400 |
| Non-POST method | HTTP 405 |

### TC-008: Duplicate Request Handling (Idempotency)

| Step | Expected Result |
|------|----------|
| 2 requests with the same distinctId within 300 seconds | 2nd request: HTTP 409 Conflict |
| Retry after 300 seconds have elapsed | Processed normally |

### TC-009: Rate Limiting

| Step | Expected Result |
|------|----------|
| 6 requests with the same distinctId within 60 seconds | 6th request: HTTP 429 Too Many Requests |
| Retry after the 60-second window has elapsed | Processed normally |

### TC-010: Analytics Consent Withdrawal

| Step | Expected Result |
|------|----------|
| Withdraw consent for a specific category | Event delivery for that category stops |
| Withdraw while offline, then come back online | Queued events are not resent |
| Consent state persists after app restart | Withdrawn state is retained |

### TC-011: Privacy Inspection

| Inspection Item | Expected Result |
|----------|----------|
| No PII in event payloads | No email/phone/name/ad ID/Android ID included |
| No project name/path/source in events | No project-related information included |
| Minimum attributes for build events | Only duration_ms and success included |
| Consent defaults to OFF | All categories OFF on a fresh install |

## Test Execution Order

1. TC-001 (Android build) → ✅ Done
2. TC-002 (Firebase Functions build) → ⏳ Deployment required
3. TC-003 (PostHog event delivery) → ✅ Done
4. TC-004 (User identification) → ✅ Done (at the same time as TC-003)
5. TC-005 (Delete API) → ⏳ Firebase deployment required
6. TC-006–TC-011 → ⏳ Firebase deployment required

## Known Limitations

- No Firebase Functions deploy permission, so actual function deployment and running TC-005–TC-011 is not possible
- The PostHog delete API processes asynchronously (takes a few minutes); immediate deletion cannot be confirmed
- Rate Limiting and Idempotency are Firestore-based and require the Firestore database to be enabled
