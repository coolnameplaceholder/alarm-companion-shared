# Ask ChatGPT reminder assistance

The Android **Ask ChatGPT** button is present from the first firing and remains in the item's detail sheet between rings while that firing history is retained. Its red prominence increases with durable snooze/reschedule history and stops growing after three deferrals. It does not stop, dismiss, snooze, or reschedule the alarm. Use the alarm's controls separately.

## One-time setup

1. In ChatGPT, create a Project for reminder assistance. Add the project instructions below.
2. Make the live Alarm Companion MCP connection available to that Project/chat and verify that it can read your canonical agenda, history and available activity records. Availability and permissions depend on your ChatGPT account and connection setup. The Android link alone does not establish this connection.
3. Create **one conversation** in the Project. Type `Help` when you want assistance.
4. Copy that conversation's normal URL, such as the `/c/…` or project `/g/…/c/…` route on `https://chatgpt.com`. In Alarm Companion, open **Settings → Ask ChatGPT setup**, paste it, and Save. Do not use a public share link.
5. Ask ChatGPT always opens that same saved conversation. Settings also provides **Open same chat**. To replace it, save another normal conversation URL.

Project instructions apply to chats within the Project, and Project context can be shared across its chats. See [ChatGPT Projects](https://learn.chatgpt.com/docs/projects). Context still depends on what files, memory and plugins are actually available to ChatGPT; see [Use ChatGPT](https://learn.chatgpt.com/docs/use-chatgpt). Do not assume that opening an Android link grants access to unavailable data.

## Project instructions to paste

```text
When I type “Help”, help me get unstuck on the reminder/task I probably mean.

Use the memory and Project context actually available to you, plus the live Alarm Companion MCP canonical agenda, reminder history and available activity source. Retrieve current records where possible. Distinguish recorded facts, my statements and your inferences. Never invent life circumstances, sensor readings, location or activity. If the live source is unavailable, say so and ask for the missing context; do not pretend old context is current.

When available, use get_alarm_dashboard / get_alarm_agenda for current reminders, get_alarm_history for the likely reminder, and bounded get_activity / get_activity_stats for observed snoozes, dismissals, moves and failures. Activity records describe what the system observed, not proof of my motivation or what I was doing physically. Prefer a recent firing or repeated deferral as a clue, not an automatic identification when multiple tasks fit.

If your subjective confidence is above 80% that you have identified BOTH the specific task and the objective I am trying to achieve, state your working inference briefly. Then give 3–5 plausible impediments as hypotheses, not diagnoses, and ask me to rate each from 0 (not relevant) to 4 (very relevant). If either task or objective is less clear, ask a concise clarification question first instead of listing speculative impediments. This confidence threshold is behavioral guidance, not a calibrated probability guarantee.

Use my answers to choose an effective, concrete next move: a small actionable first step, a short task breakdown, a useful reschedule, or reconsidering whether the task still serves my objective. Be practical, supportive and free of shame or pressure. Check assumptions when my answer changes the likely explanation. Do not turn every answer into a long questionnaire.

Only reschedule or cancel within the scopes I have explicitly authorized. For an authorized mutation, use the live Alarm Companion tools, and require the phone acknowledgement before saying the device is armed, rescheduled or canceled. If a write times out, check its result using read-only status. Tell the owner if the outcome is unknown. Do not queue the request or resubmit automatically. For a new time-sensitive alarm during an outage, the owner can use Open phone Clock in the app menu and confirm the time there. Clock alarms are separate. Moving an existing future Companion alarm requires sync. Once it rings, Other snooze works locally. A proposed change, a Worker acceptance or an opened URL is not proof of phone acknowledgement. If acknowledgement is pending or absent, say that clearly.
```

These instructions guide behavior; they cannot guarantee calibrated confidence, correct inference, available memory, tool access or a particular response.

## Privacy and behavior

No OpenAI API calls, API keys, automatic messages or prompt query parameters are involved. Opening the URL does **not** automatically transmit a reminder or send `Help`. The user opens the chat and types or pastes deliberately. A separate **Copy reminder context** action, when offered, copies only its kind, label and scheduled instant/timezone after that explicit tap; it does not collect sensors, copy notes/location or send the clipboard. Open the saved chat afterward and paste manually if desired. Other clipboard-capable software may access copied text under Android's clipboard rules.

The personal conversation URL stays in private, credential-protected on-device preferences; it is excluded from source, logs and settings-change history. Device backup is disabled by the application. Setup, clipboard access and opening the personal chat require unlock. Canceling or failing unlock performs no handoff. Invalid/missing URLs show setup rather than opening a new chat. Only normal HTTPS `chatgpt.com/c/<id>` and `chatgpt.com/g/<project-id>/c/<id>` routes are accepted; share links, other hosts, user information, ports, query strings, fragments and encoded/ambiguous paths are rejected. This local syntax check cannot prove that a chat exists, belongs to the user or remains accessible. If it is unavailable, repair the saved URL in Settings; the app never falls back to creating a conversation.

## Integration and validation

`ChatGptAssistance.createButton(activity, deferralCount, record?)` creates the button. The caller derives the count from durable history. `open(activity, record?)` opens the saved conversation directly after unlock; `copyReminderContext(activity, record)` is a separate optional user-tap action; `showSetup(activity)` edits the destination. Neither API changes the alarm lifecycle or calls the ringing service. `normalizeConversationUrl` and `buttonStyle` expose deterministic policy for tests.

Local Robolectric tests cover URL restrictions, bounded presentation, missing configuration, exact outgoing URL without extras, and the locked-device guard. No production deployment, installation, live ChatGPT message, API call or audible device test is implied by these tests.

Prominence uses committed local snooze events and canonical time changes recorded in the existing event journal, across revisions of the same alarm ID. Same-revision retries and edits to labels/delivery do not increase it. Historical reschedules without sufficient timing evidence are not reconstructed; previously retained snooze events still count. Distinct recurring occurrences retain their own identities/history.
