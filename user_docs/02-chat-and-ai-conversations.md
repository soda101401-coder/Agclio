# 02 — Chat & AI Conversations

The **Chat Screen** is your primary workspace for talking to AI agents, asking questions, giving coding instructions, reviewing work, and seeing what actions the AI is performing.

---

## Mark up a selected image

Use **+ → Gallery** and pick one image. Drag over the preview to draw up to three numbered boxes. **Undo box** removes the last box. Add the marked copy to the current draft or add the original without edits. The source file is untouched and nothing is sent automatically. Selecting more than one image adds them through the usual attachment flow. ACP sessions without native image support keep the original attachment option.

DSH 的计划模式在等待下一个步骤时会提示，快捷面板与 `/plan` 使用同一会话状态；`/plan off` 不发送消息给模型。聊天里的权限选择只用于当前会话（新聊天只用于这次草稿）；未来会话的默认权限在 DSH 设置中修改。
DSH 会在执行记录里显示已报告的上下文压缩结果。压缩前后 Token 由运行时提供，点开可以阅读原生摘要。工作流子任务有起止时间时可查看耗时。DSH 的推荐操作仍可在输入框上方直接处理。Claude 的压缩完成事件也会留下记录，原生总结到达后会接到同一条记录。


## 💬 1. Understanding the Chat Screen Layout & Controls

When you are on the Chat screen, you will see:
1. **Top Bar**:
   - **Drawer Icon (☰)**: Opens your chat history drawer, search, previous conversations, and session manager. Recent chats use Today, Yesterday, and Earlier in place of a time on every row; projects, search, and archives retain dates. Tap a subagent count at the end of a row to view its history list without leaving the current page.
   - **New Chat**: Tap the `+` icon or tap **New Chat** to start a clean session with fresh context.
   - **Choose project**: Tap the folder icon (**Choose project**) to open the workspace folder browser (**Choose the project folder**). This tells the AI which folder on your phone or server contains your code.
     In a new local Codex or OpenCode chat, select an existing shared project or enter its working directory before sending your first message. The IDE and local Git view use the selected project. If you renamed a directory, select its new name.
   - **Execution records** appear in a collapsible capsule at the first grouped step in Standard view. Tap it to show the records, then tap a tool or changed file to see its details. Common live statuses use the same wording across agents. Native activity, such as a reported Codex hook, can show its name and result in the same list. Approvals, questions, and errors remain visible. Detailed view shows individual steps in order. A thinking-only reply keeps the same tappable capsule when thinking finishes, without replaying the animation when you return to the chat.
   - **Collapsed composer** shows the agent’s current stage while a turn is running, such as searching or editing files. Tap the capsule to reopen the composer.
   - **Inline media**: Tap Play on an audio or video card. Starting another clip pauses the first. Use the speed control for voice notes or Download to save a clip. Live playlists are for streaming only.
   - **ACP replies** show images, audio, embedded resources and resource links as non-clickable placeholders, including in replayed replies. Tool details label these attachments without displaying encoded data.
   - **File and commit references** appear as tappable capsules. Long labels keep their full target. In a chat at the Linux home directory, a filename listed after a shared project path on the same line can open a direct child of that project. Ordinary emphasis remains text.
   - **Agent Selector**: A pill at the top allowing you to switch between **Antigravity**, **Claude Code**, or **OpenCode**.
   - **Model Selector**: Displays the currently selected model. Tapping it opens the Model Selector bottom sheet with live quotas and thinking effort levels.
   - **Quick settings**: The highlighted segment with **Next turn** is ready for your next message, not active yet. A selection that is awaiting confirmation or failed does not highlight as a new setting.
   - **DeepSeek Harness**: When the host locks the current chat’s agent preset, the model panel displays it as read-only. Permission controls are separate.
   - **Minimize to Bubble**: Tap the bubble icon in the top bar to shrink Agclio into a floating Android overlay window (`FloatingChatActivity`), letting you chat while using other apps.
   - **Chat Telemetry & Tokens**: Pull down the top Agent capsule to check context, compact it when available, or open Usage details. Expand Diagnostics for server logs. Swipe up on the handle, tap outside, or press Back to close. Swipe the capsule sideways to switch Agents.
2. **System Status Banners**:
   - **Antigravity Disconnected**: Displays at the top if the connection to the AGY Hub is lost, alongside an automatic reconnection indicator (*"Connecting to Antigravity..."*).
   - **Account Verification Required**: Displays if your account session needs re-authentication.
3. **Conversation Stream**: The feed displaying your messages and the AI's replies.
   - Your first message stays visible as Codex, DeepSeek Harness, or Paseo opens the native session. The bubble displays the text you entered.
   - **Jump to Bottom**: Tap the floating down arrow to return to the latest message.
4. **Chat Input Bar**: The bottom area where you type messages, attach files, dictate a draft, or start a voice conversation.
   - When a chat has a plan or child-agent activity, tap the compact status pill above the input on the right to see the details. The same pill stays on the right in both workspace layouts.

---

## 🗂️ 2. The Chat History Drawer

Open the **Chat History Drawer** to find and resume conversations. Workspace grouping, agent filters, and archived conversations are views of the same drawer, not separate history stores.

**Saved chats** in **Settings → Chat → Agent memory & history** are a separate legacy archive for reading, editing, or exporting older records. They are not another list of resumable conversations. To import an OpenCode JSON session exported by OpenCode, use **Import OpenCode session** in OpenCode settings instead. See the [settings reference](13-settings-reference.md#4-chat-history-context-and-instructions).

- **New Chat**: Starts a clean conversation with a fresh context.
- **Search Conversations**: Use the existing search button at the top of the drawer. The search field expands in place; the Agent selector filters conversations by provider.
- **Background conversation capsule**: The existing capsule puts live approval and reply requests first, including requests from collapsed child conversations when available. One item opens its chat directly; multiple items open a list above the capsule. Approve or reply in the original chat.
- **Active CLI Process Dialog**:
  - When a chat has a live Antigravity CLI process active in the background, a green status pill appears. Tapping it opens the **Active CLI Process** dialog:
    - *"A live Antigravity CLI process is running in the background for this chat:"*
    - Details displayed: **PID: <pid>**, **Model: <model>**, **Uptime: <n>s**, and state **"RUNNING"**.
    - Buttons: **Terminate & Free RAM** (shows confirmation *"Terminate this instance to immediately free RAM?"*) and **Keep Running**.
- **Conversation List**: In **By Project**, each workspace header shows its conversation count. Expanded conversations use the same flat rows as **Recent Chats**.
  - Tap a workspace header to expand or collapse its preview. Use **Expand all / Collapse all** beside **Workspaces** to control all previews.
  - Tap **View all conversations** to open the full workspace history without expanding the entire main list. Return with the back button.
  - Use **Archive** beside the conversation title to browse archived chats. The Agent selector filters both normal and archived conversations.
- **Conversation Overflow Menu (⋮)**:
  - **Fork Conversation**: Branches the conversation from that exact point, allowing you to try an alternative approach without losing earlier history.
  - **Rename chat**: Opens a dialog to edit the conversation title.
  - **Copy Conversation ID**: Copies the internal session identifier to your clipboard.
  - **Export Markdown (.md)**: Saves the chat messages and code blocks as a standard markdown file.
  - **Export Standalone HTML**: Generates a self-contained, beautifully styled HTML document you can open in any browser.
  - **Share**: Bundles the session into an interactive replay package (shows toast: *"Preparing .antigem share..."*).
  - **Delete Conversation**: Opens the *"Delete Conversation?"* confirmation dialog to permanently remove the chat.
- **Bottom Drawer Bar**:
  - 👤 **Accounts**: Shows who is signed in for each agent, current subscription tier, and sign-in status.
  - ⚙️ **Settings**: Opens the main app settings.

---

## ✍️ 3. Input Bar: Messages, Attachments & Voice

The bottom input bar is packed with productivity controls:

### A. Typing and Prompt Placeholders
- **Reply Quote**: The input box displays **Reply to [Model]...** (e.g. *"Reply to Gemini..."* or *"Reply to Claude..."*).
- Type your prompt and press the **Send** button (arrow icon on the right).
- In a new conversation, your first message appears in the conversation stream as soon as the app has the message to display. The Agent's execution status appears below it as work starts.
- When the agent is responding, the send button transforms into a **Red Square (Stop button)**. Tap it anytime to immediately abort generation.

### Keep an existing turn working in the background

When the app can verify an eligible local Codex or ACP turn, **Continue in background** is available in the chat composer's **+** menu. Sending a message does not open a card. The status strip appears only after retention has been accepted. This keeps the same turn, account, project and model for up to ten minutes of additional retention; it does not send a new message, change permissions, or start a second Agent. Return to the original chat for an approval or reply. **Stop this turn** targets only the original live turn. If stop cannot be confirmed, the app reports it as unconfirmed.

After Android interrupts the app, reopen the original Codex chat. Where the native provider and original project/account can be verified, **Check status** reads that turn's result without starting work. If the app can no longer confirm that a previously observed turn is still running or waiting, the strip says the status is unavailable. A provider without an exact turn receipt, including ACP connections that only restore history, cannot verify interrupted work this way. The app never automatically resends the prompt. A foreground service does not guarantee progress after force-stop; Codex's own Goal controls remain separate.

### B. Attachments (`Add attachments`)
Tap the paperclip icon (**Add attachments**) to open the bottom sheet titled **Add to Chat**:
- **Photo / Image**: *"Attach an image for multimodal vision & analysis"* — opens device image picker for screenshots, photos, and UI diagrams.
- **Document / File**: *"Attach a PDF, text, or binary file from your device"* — opens the device picker for files such as PDFs, logs, and MP4 recordings. When the agent needs a file path, the attachment card shows progress as the app copies the file to the agent's device.
- **Antigravity ACP**: On this phone, supported Antigravity CLI versions (1.5.27 or newer) can send selected PDFs and videos as part of your prompt when the session announces support. Large files still use the existing attachment reference when one is available.
- **Attachment Preview Strip**: Selected attachments appear as cards above the input bar:
  - Tap any card (**Open [name]**) to preview its contents.
  - Tap the cross button (**Remove**) on a card to detach it before sending.

### C. Dictation and voice mode

Tap the microphone to dictate into the draft; tap Stop to finish. Review before sending. The waveform opens voice mode when the composer is empty. Microphone access is requested only when you start. Leaving chat or putting the app in the background stops capture. Read Aloud on a response does not require microphone permission.

**Auto** uses Agent phone mode in the current conversation. **Chat only** asks the model to keep replies conversational. The call’s reasoning setting offers **Off** and **Low**, using a supported option when the model exposes one. A team badge shows active local team members, and completion updates can play between spoken turns. Select **AGY Native** or **Codex Native** in the voice settings to use those engines explicitly.

In **Settings → Voice & Speech**, set dictation or Agent voice recognition to **System Offline**. Use a language tag such as `zh-CN` or `en-US` (blank follows the device), then download the matching system language pack if offered. Android manages the download. If it is scheduled or progress is unavailable, reopen the page to check for **Ready**. A phone without an on-device recognizer cannot use this mode. No online fallback is selected. Old model archives are not active packs; deleting them is optional. Read Aloud needs an installed offline system voice.

Dictation works across writable chats because it adds ordinary text, not an audio attachment. For spoken interaction with the selected agent, choose **Agent** mode and connect the chat first. OpenAI Realtime and Gemini Live are separate voice sessions. With an API provider, dictation sends audio and speech synthesis sends readable text to your configured endpoint. In cascaded mode the transcript goes to this chat’s agent after a pause, or after confirmation if auto-send is off. Realtime and Live send microphone audio to the selected provider while connected and unmuted.

In a local Codex chat, **Auto** tries Codex native realtime voice when you start a call. You can call from a new draft before sending a message. If native realtime fails to start, Auto switches to cascaded voice. Cloud Codex chats use cascaded voice in Auto mode.

---

## 💬 4. Message Bubble Actions & Controls

In an idle local Antigravity ACP session (CLI 1.5.28 or newer), long-press a completed reply and choose **Fork from this reply** when available. The new conversation keeps the history through the turn that contains that reply. If Antigravity did not supply a verified fork point, the action is unavailable; it never forks the entire conversation instead.

Every message bubble in the conversation stream provides interactive tools:

### User Message Actions:
- **Edit prompt**: Tap the edit pencil icon on your prompt. The **Edit Message?** dialog opens, allowing you to edit the original text and optionally add: *"Explain why or give new instructions to AI (optional):"*.
- **Retry prompt**: Tap the retry icon to re-send your message to the agent immediately.
- **Copy message**: Copies your prompt text to the clipboard (labeled `"Copied Prompt"`, displays toast *"Copied prompt"*).

### Assistant Message Actions:
- **Copy message**: Tap the copy icon to copy the AI's reply to the clipboard (labeled `"Copied Response"`, displays toast *"Copied response"*).
- **Select text**: Tap the select text icon to open the **Select text** sheet. This lets you highlight and copy specific sentences or paragraphs rather than the whole response.
- **Regenerate response**: Tap the refresh icon. The dialog prompts: **Regenerate response?** (*"The conversation from this point on will be replaced with a new answer."*). Confirming discards later turns and re-runs the turn with the active model.
- **Data cards**: With rendering guidance enabled, new chats receive examples for metrics, statuses, comparisons, charts, and tables. Long key/value pairs and before/after comparisons wrap onto separate lines when space is tight.
- **HTML previews**: Interactive HTML is displayed directly in the conversation without an outer card. Expand tall previews or open them full-screen; the preview controls also offer source, download and other available actions.
- **Downloads**: Use a generated file, photo, video, audio clip or HTML preview’s Download action to save it directly into your phone’s **Downloads** folder. Opening an attachment or a file link to preview it does not add a download.
- **Show Details / Show less**: For lengthy responses, tool calls, and thinking processes:
  - Tap **Show Details ▼** to expand full logs, stdout, stderr, and reasoning traces.
  - Tap **Hide ▲** (or **Show less ▲**) to collapse them back to a tidy view.

---

## 🧠 5. Special Feed Elements: Tool Calls, Choices & Approvals

When an AI agent is working on your request, several special visual elements may appear in the conversation stream:

### 1. The "Thinking" Accordion
Models with extended reasoning do internal brainstorming before answering:
- **What it looks like**: A collapsible row labeled **"Thinking..."** while streaming, and **"Thought for [time]"** when finished.
- **How to use it**: Tap anywhere on the row to expand it and read the exact chain of thought. Tap again to collapse it.

### 2. Tool Call Cards (`AgentToolCallCard`)
When the AI agent performs actions on your phone (terminal commands, file edits, web searches):
- Displays the tool name (e.g. `pnpm install`, `write_to_file`).
- Expand the card to inspect parameters and execution output.

In Codex Cloud, the file change card lists only changes the CLI confirms it applied. Failed attempts do not add files to the list.

### 3. Approval Cards (`PENDING_APPROVAL`)
When the app is set to ask before running commands, or when the agent asks for approval:
- When the agent attempts an action that requires confirmation, execution pauses and an approval card appears.
- Review the proposed command or file diff, then tap **Approve** to proceed or **Deny** to cancel.
- From an Android live update, tap **Review** to open the conversation and see the current request. The notification does not approve or deny a tool for you.

### 4. Interactive Questionnaires (`ChoiceQuestionnaireCard`)
When an agent invokes `ask_question`:
- Renders an interactive questionnaire card with selectable choice pills or checkboxes, plus a write-in field.
- Tap your answer and tap **Submit**. The card answers the agent automatically.

### 5. Plan Mode (Claude Code)
When Claude Code enters planning mode:
- The UI displays the plan status and tools like `ExitPlanMode`.
- Once the plan is reviewed, tap **Finish** to exit plan mode and begin implementation.

### 6. Queued Messages Card
If you type and send a message while the agent is busy working:
- Your message is placed in the **Queued Messages Card** at the bottom of the feed.
- The agent will automatically consume and address your message as soon as the current step finishes.
- Attachments stay with the message when it is queued or promoted to an in-progress instruction. A stopping or undo action clears an instruction that never reached the agent, so it does not remain in a waiting state.

---

### ACP session settings

When an ACP session is connected and reports options, choose **Session settings** from the model shortcut card or full model list. Both open the same page for native controls such as mode, reasoning level, and provider-specific permission settings. Advanced options are also accessible from the input bar's **+** menu. Drafts without an active session and agents that do not report options do not show the entry.

## ⚡ 6. Slash Commands (`/`)

Whenever you type a forward slash (`/`) into the chat input bar, an auto-complete popup list appears:
- `/plan` — Instructs the agent to break down your task into a detailed step-by-step implementation plan before making changes.
- `/goal` — Tells the agent to work autonomously without stopping until the task is completely finished and verified.
- `/grill-me` — Asks the agent to interview you with clarifying questions to make sure all project details are crystal clear.
- `/boost` — Activates maximum reasoning effort for tricky algorithmic or debugging problems.
- `/learn` — Teaches the agent a specific rule or convention you want it to remember for future chats.

---

## 🛠️ Troubleshooting Chat Issues

### ❌ Symptom: Live dictation hears nothing or shows "No speech recognized".
- **What to check**: Check microphone permission and ensure dictation is not paused.
- **How to fix**:
  1. Grant microphone permission in Android **Settings → Apps → Agclio → Permissions → Microphone**.
  2. If the banner shows *"Dictation paused (tap resume to speak)"*, tap the **Resume** button.
  3. Speak close to the phone microphone and avoid noisy background environments.


### ❌ Symptom: Regenerate response behaves oddly or duplicates answers.
- **What to check**: Check if you regenerated from an earlier message in the conversation.
- **How to fix**: Regenerating removes all messages *after* that turn and generates a fresh answer. If you want to keep the old branch, use **Fork Conversation** from the drawer menu first!

### ❌ Symptom: The AI is stuck waiting and won't proceed.
- **What to check**: Look through the chat feed for a **PENDING_APPROVAL** card or an interactive questionnaire.
- **How to fix**: The AI cannot proceed until you tap **Approve** on the tool card or select an option on the choice questionnaire. If no card is visible, tap the red **Stop button** to interrupt the agent.
