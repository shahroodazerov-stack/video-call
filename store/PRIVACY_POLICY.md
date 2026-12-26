<!-- Draft. Fill every [[BLANK]], have it reviewed, and publish it at a public URL before submitting to Google Play.
     The signed release job fails while a blank is left. Facts come from DATA_SAFETY.md; keep the two in step. -->

# Aether privacy policy

Effective date: [[EFFECTIVE_DATE]]

Aether is run by [[COMPANY_NAME]], [[COMPANY_ADDRESS]]. Contact us about privacy at [[PRIVACY_EMAIL]].

## What we cannot read

Messages, calls, photos, videos, files, stories, your profile name and picture, and backups are end-to-end
encrypted or encrypted on your phone. Our servers handle them only as ciphertext. The one exception: if you report
someone and choose to attach messages, we receive the text of those messages.

## What we process

| Data | Why | How long |
|---|---|---|
| Phone number (optional with a passkey) | Sign-up and abuse prevention. We store only a keyed hash, not the number. | Until you delete your account |
| Username (optional) | So people can find you | Until you remove it or delete your account |
| Public keys, device identifiers, last-seen time | To deliver messages and calls securely | Until the device is removed or the account is deleted |
| Push token or push address (optional) | To wake your phone for new messages and calls | Until the device is removed or the account is deleted |
| Undelivered encrypted messages | Delivery | Deleted on delivery, and after 30 days at most |
| Encrypted media | Delivery | 30 days, or until you delete your account |
| Encrypted backups (optional) | Restoring your history | Until you delete your account |
| IP address | Connecting you to our servers and relaying calls | Our gateway keeps no request log |
| Call setup information (who is calling whom) and call links you create | Connecting calls | Setup is relayed, not logged; a link until it is removed or your account is deleted |
| A hash of your public keys in an append-only transparency log | So others can detect a swapped key | Kept, also after account deletion |
| Account suspensions | Enforcing our rules | If a suspended account is deleted, the phone number hash stays on the suspension |
| User reports: reason, your note, the messages you attach, both account ids | Acting on abuse | 90 days after the report is closed. Child safety reports are kept until a person removes them. Deleting an account does not delete reports about it. |
| A record that an account was deleted (random account id and time) | Audit | Kept |

Link previews: if you turn them on, the address of a link you send is fetched by our server and cached in memory
for up to an hour. Speech-to-text runs on your phone; the model is downloaded from alphacephei.com.

Crash reports are off unless you turn them on. They stay on your phone unless you share one yourself.

## What we do not do

No advertising, no analytics SDKs, no selling of data. Your contacts are matched with blinded values; their numbers
never leave your phone.

## Who processes data for us

- Twilio sends the one-time code to your number.
- Google (Firebase Cloud Messaging) or your UnifiedPush provider delivers wake-up pushes, which carry no message content.
- Our hosting provider: [[HOSTING_PROVIDER]].

We disclose data when the law requires it. We can only disclose what we hold, which does not include message content
except what was attached to a report.

## Your choices

Delete your account in the app (Settings, Security, Delete account) or at [[GATEWAY_URL]]/account/delete. To ask for
a copy or correction of your data, or to complain, write to [[PRIVACY_EMAIL]]. You may also complain to your data
protection authority.

## Children

Aether is not for children under [[MINIMUM_AGE]].

## Changes

We will post changes here and update the effective date.
