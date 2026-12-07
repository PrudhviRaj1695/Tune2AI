# Privacy policy: Tune2AI Studio (DRAFT)

> Draft for review by a lawyer before publication. Fill in the bracketed items, host this page at a public URL, and
> give that URL to Google Play Console. It describes what the app does today; change it when the app changes.

Last updated: [date]
Who we are: [developer or company name], [contact email], [postal address]

## The short version

Tune2AI Studio runs an AI model on your phone. Your chats, documents, messages and the search index built from them
stay on your phone. We have no server that receives them, and the app has no analytics, advertising or tracking.

## What the app reads, and only when you allow it

| What | Why | When |
|---|---|---|
| Files and folders you pick | So answers can come from your documents | Only the folders and files you choose |
| Text messages (SMS) | To answer questions about your messages and to total your spending from bank messages | Only after you connect Messages and allow the permission (full build only) |
| Calendar, contacts | To answer questions about your schedule and people | Only after you connect each one and allow it |
| App notifications, call history | To answer questions about them | Only after you connect each one and allow it (full build only) |
| Installed apps list | To answer "which apps do I have" | Only after you connect it |

Each connection can be turned off at any time in the app, which deletes what it indexed. **Settings → Your data → Erase
everything** deletes chats, the search index, picked folders, connections and downloaded models.

## Where your data goes

- **On your phone:** everything above is processed and stored in the app's private storage. Android backup is off for
  this app, so it is not copied to Google or to a cloud backup by the app.
- **Model downloads:** when you download a model, your phone contacts Hugging Face (huggingface.co) to fetch the file.
  Hugging Face sees the request like any web download (your IP address and the model you asked for). No documents or
  chats are sent.
- **Remote model (optional, off by default):** if you enter an address and key for a remote AI service, the text of
  your chat messages is sent to that service over HTTPS to get a reply. Text from your documents, messages, calendar
  and other connections is not sent to a remote model. The key is kept in memory only and is forgotten when the app
  closes. The service you choose has its own privacy policy. Turn on **Private** in the chat to stop all use of remote
  models.
- **Reporting an answer:** the report button opens your phone's share sheet with the question and answer. Nothing is
  sent unless you choose where to send it.

## What we do not do

We do not collect, sell or share your personal information. We do not use your data to train models. We do not run
ads. We do not read your documents or messages on any server.

## Security

Data is stored in the app's private storage, which other apps cannot read on an unmodified phone. [If app lock and
encryption at rest are added, describe them here.]

## Your choices and rights

You control every connection, can delete everything from inside the app, or remove all data by uninstalling the app.
Because we hold no copy of your data, there is nothing for us to export or delete on a server. If a law that applies to
you (for example India's Digital Personal Data Protection Act 2023 or the GDPR) gives you further rights, contact us at
the address above.

## Children

The app is not directed at children under [13/16, per your target countries].

## AI answers can be wrong

Answers are produced by a language model and can be inaccurate. Totals from bank messages cover only recognised message
formats and are not financial advice.

## Changes

We will update this page and the date above when the app's handling of data changes.
