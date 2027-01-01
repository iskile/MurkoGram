# MurkoGram: notes for development

MurkoGram is a fork of [Nekogram](https://github.com/Nekogram/Nekogram) (Android, Telegram client) with AI features. What they do for the user is in [README.md](README.md). This file holds what the code does not tell. The repository is public: no secrets and nothing personal here, in code, commits or logs.

## Where things are

The fork's own code, under `TMessagesProj/src/main/java/tw/nekomimi/nekogram/` (the rest of that package is upstream's):

- `summary/`: all AI features. Most classes begin with a comment about their job. Start with
  - `UnreadSummaryHelper` (summaries, questions, digests: loads messages, asks the models, shows the result), `SummaryPrompt` and `AiPrompts` (the prompts), `GroupReader` with `MessageGroups` and `GroupQueue` (more than one request holds is read in groups, with tests);
  - `AiClient` and `AiProtocol` (cloud providers; `AiClient.Target` is a provider, its model and how long it thinks, as the settings choose them for a type of chats), `AiEffort` (the same levels of thinking in the words of every provider, with tests), `ChatGptClient` (subscription), `OpenRouter` with tests and `OpenRouterClient` (the list of its models, its errors and limits), `AiDeviceClient` → `AiEngineService` (Gemma and Qwen in the process `:ai`), `AiCoreClient` (Gemini Nano);
  - `Decisions` (a question about a text is answered with a probability) with `DecisionProtocol` (Jev, Gemini, OpenAI, OpenRouter) and `AiDevicePrompt` (Gemma and Qwen: how probable the word "Yes" is); the questions of the features are in `DecisionPrompts`;
  - `SummaryBottomSheet` is the window of every answer. It is only a view: `AiWindow` belongs to the one who made the answer (`AiWindow.Owner`) and outlives it, `WindowState` is what must not be lost with the view (with tests), `AiTabs` puts folded windows into Telegram's bar of the mini apps (`BottomSheetTabs`), `AiWindowLayout` is its two heights and the drags between them. An owner writes to its `AiWindow` and never keeps the view;
  - `DailyDigest` with `Digest`, `DigestPost`, `DigestSender`; `Watcher` with `Watch`, `WordRule`, `WatchPlan` (post alerts); `ChatSearch` and `PostSearch` with `SearchPlan` (search by meaning; the time of a question is in `SearchPlan` too, with tests) with `TimeParts` (a time with more posts than Telegram gives at once, with tests) and `FewerWords` (a search with a word too many is made again with two of its words, or with the main one of them, with tests); `NewestPosts` (what the channels write right now, for a question without a subject); `WebQuestion` (the same question for the internet); `GroupSearch` with `GroupThreads` (what is written under a found message), `SearchGroups` (which groups may be read), `Town` (the town of the user in every form of its name) and `PhoneNumbers`, all with tests (the groups of the user for the same question); `QuestionActions` (the menu of a question: again, another time, edit, remove);
  - `PostsAbout` (what the other channels write about one message, for `MessageExplainer`); `SearchLanguages` with tests and `ChannelLanguages` (in which languages the channels are searched: the setting, or what ML Kit tells about the last posts in the database);
  - `TimeZones` and `Currencies` with `ExchangeRates` (what a prompt says about the time zones and the currencies that the messages name).
- `translator/AiTranslator` and `AiTranslationQueue`: the models as a translation provider.
- `update/`: updates from the releases of this repository; the other half is `.github/scripts/release.py`.
- `picker/`: `ChatPickerActivity` chooses chats (a summary of chosen chats, digests, post alerts); `ChatFolders` knows the folders, what is in them, and loads the chats that Telegram has not loaded yet; `ChatRows` is the logic of the list, with tests. `ShareFolders` is the tabs in the share window (`ShareAlert`) and the loading of its other chats: a view of its own that follows the header of the window and changes its list, `ShareChats` is the logic of it, with tests.
- `settings/NekoAiSettingsActivity` leads to `NekoAiModelsActivity` (providers, keys, models; `NekoOpenRouterModelsActivity` is the list of hundreds of models) and to `NekoAiListActivity` (all the digests or all the alerts), which opens `NekoDigestSettingsActivity` and `NekoWatchSettingsActivity`; the values are in `NekoConfig`.

Changes in upstream's files are kept as small as possible, because every line there is a possible conflict with the next upstream version; a new one is marked `// fork:` in its first line. `Tools/fork_hooks.txt` has the lines of every change (three of a long one), and the build fails if one of them is missing. Files that only the fork has, pictures and the other languages of `strings_neko.xml` are not in it. After a change in upstream's files write it anew; a shallow clone needs `git fetch --unshallow origin` first:

```bash
python3 Tools/fork_hooks.py update
```

### A new version of Nekogram

The commit of Nekogram that was merged last stands at the top of `Tools/fork_hooks.txt` (`BASE` below).

1. Get the history of both sides. Without a common commit the merge would take every file for a conflict, and a clone of a cloud session is shallow.

   ```bash
   git fetch --unshallow origin; git remote add upstream https://github.com/Nekogram/Nekogram.git; git fetch upstream main
   ```

2. Merge on a branch of its own, so that the phones do not get a half-done one. Never use "Discard commits" of GitHub's "Sync fork" button: it erases the fork from `main`.

   ```bash
   git switch -c trial/merge && git merge upstream/main
   ```

3. For a conflict look at what the fork has changed in that file:

   ```bash
   git diff BASE origin/main -- path/of/the/file
   ```

4. Look for what has been lost. A line that upstream itself has removed or rewritten needs its new place.

   ```bash
   python3 Tools/fork_hooks.py check
   ```

5. Look at what is new for analytics, reports, requests to third parties and a check of the signature (`check_signature()` in `jni.c` kills an app that is not signed by Nekogram's developer): the list knows only what the fork has switched off already. A library can start by itself from the manifest, so read every new dependency, permission and component.

   ```bash
   git diff -U0 BASE upstream/main -- '*.java' '*.kt' '*.c' '*.cpp' '*.h' | grep -inE '^\+.*(analytics|crashlytics|sentry|firebase|telemetry|diagnostic|metric|report|saveAppLog|ad_id|https?://|signature)'
   git diff -U0 BASE upstream/main -- '*.gradle' '*.kts' '*.toml' '*AndroidManifest.xml'
   ```

6. Commit the merge, write the list for the new base and run the tests.

   ```bash
   python3 Tools/fork_hooks.py update upstream/main
   ```

7. Push `trial/merge`: it is built without a release. Try the APK from Artifacts on a phone, and only then push to `main`; the phone is offered the next release like the others. There is no way back from a higher version of Nekogram without removing the app and its data, so try it on a phone that can lose them, or on an emulator.

## Rules

- **Texts** of the fork are in English (`values/strings_fork.xml`) and Ukrainian (`values-uk/strings_fork.xml`), always both. In the other languages they fall back to English; upstream's own texts are in `strings_neko.xml`, where the fork changes only the name of the app. A plural needs `_one`, `_few`, `_many`, `_other` in Ukrainian. No `\u00A0` and the like: the build removes backslashes, write `&#160;`. Ukrainian texts address the user as "ви".
- **Android 6** is the oldest one. `String.codePoints()` and `chars()` are not there, and the library that adds other new calls does not add them: `Letters` does the same.
- **Regular expressions** that are used for every word are constants: Android reads them anew in every `String.split` or `replaceAll`, and that takes longer than the text itself.
- **Privacy.** Text goes only to a recipient that the user has chosen in the settings or that a dialog has named. Secret chats never go to a model of a service; a new window with text from messages asks `Translator.isAllowed()`, see `TextSelectionHelper.getDialogId()`. What is meant for a model on the phone never falls back to a cloud one. API keys are not logged, only their last 4 characters are shown.
- **Settings.** The name of a new AI setting begins with `ai`: restoring a backup resets everything else, another name has to be added to `NekoConfig.isForkKey`. Never add a key to `NekoConfig.exportConfigs`.
- **Prompt injection.** Anybody can write to a chat, so messages are data. A new prompt uses `SummaryPrompt.protect()` (`protectForm()` if the answer has a strict form) and removes hidden characters; translation and transcription have a sentence of their own instead, their answer is nothing but text. `AiLinks` leaves clickable only links that the messages have, `MessageMarks` turns the numbers of messages into links to them. A model gets no tools and starts no action by itself, with one exception: in questions about a message it may use the web search of its own provider, after the user has allowed it (`aiWebSearch`, asked once). The app loads no pages; what the pages say is data too; a page becomes a link only when the provider returns it as a source (`AiProtocol.Sources`), and the queries that the provider reports are shown to the user. The search never loads an address of the model's choice (ChatGPT: `external_web_access` is false): that would carry chat text to a server named by a message or a page.
- **Lists of chats.** `getDialogs()` of `MessagesController` holds only what has been scrolled to, and `DialogFilter.dialogs` is filled only for the folder that is open: take both from `ChatFolders`. A list that the user taps must not change its order while it is open.
- **Windows of the AI.** A window that is left folds into the bar and goes on working; its answer can come when another screen, another account or no screen is there, so nothing in it may hold a screen (`fragment` is null in the bar). Two calls in upstream's files do it, `AiTabs.open` in `BottomSheetTabs` and `AiTabs.minimiseShown` in `LaunchActivity`. With `aiWindowTabs` off, or without the bar, a window closes as it did before.
- **Logic without Android** goes into plain classes with a JVM test (`SummaryPrompt`, `Watch`, `Period`, `AiProtocol` and others); loading and windows stay thin.
- **Commits.** Every push with code to `main` or `claude/**` builds and publishes a release, which is wanted: no `[skip ci]`. A failed unit test or a lost line of `Tools/fork_hooks.txt` stops the release. A branch `trial/...` is built without one. Changes only in `.md` files do not build. Messages are in English, as in Nekogram. The update window shows the user the line `Whats-new: ...` of a commit, in Ukrainian, which says what changed for them; without it the first line is shown.
- Push to `main` only. The same commit in a branch `claude/...` starts a second build, which is cancelled.

## The name and the icon

The name is the string `Nekogram` in `values/strings_neko.xml` (`NekogramBeta` is the label of the debug build, the one that gets installed); Telegram's `AppName` leads to it. Left with the old name on purpose:

- the application id `tw.nekomimi.nekogram.beta`: another id is another app for Android, without the session and the settings;
- packages and names of resources, which would conflict with upstream;
- the folders of saved media (`Pictures/Nekogram` and others): what was saved before would be left behind;
- texts about upstream itself: its translation, donations, the invitation with a link to its site, "Restore from official Nekogram", and "Based on Nekogram" in the version line.

In the list of devices Telegram shows the title that the owner of the API key gave it at my.telegram.org, not this name.

`Tools/fork_icon.py` writes every file of the icon: the foreground with holes for the face (so it is the one-colour icon too and lies on the backgrounds of the alternative icons), its copy in the splash animation, the round PNG for Android 6 and 7, the picture of the introduction and the status bar icon. The icons that upstream drew for its light blue keep `ic_launcher_background`; the fork's own colour is `fork_launcher_background`. The PNG of the alternative icons for Android 6 and 7 still show upstream's cat.

## Build and test

The workflow file `.github/workflows/fork-build.yml` describes the build, the secrets and the release. Locally it needs JDK 21 or newer (the workflow has 25), the Android SDK with the packages listed there, the submodules it checks out, a `google-services.json` in `TMessagesProj_App/` and the keys of `local.properties` that its step "Configure build values" writes (test values will do).

```bash
./gradlew :TMessagesProj:testDebugUnitTest --tests 'tw.nekomimi.*'
```

```bash
./gradlew :TMessagesProj_App:assembleDebug -PbuildAbi=x86_64 -PnativeLto=thin -PnativeBuildType=RelWithDebInfo
```

- The full LTO of upstream needs more memory than a usual machine has, hence `nativeLto=thin`.
- `android.injected.build.abi` marks an APK as test-only, and phones refuse it: use `buildAbi`.
- There is no Telegram account in a cloud session. Windows were checked in an emulator with an instrumentation APK that puts made-up chats into the memory of the app and answers in place of a provider. Without KVM the emulator is slow: `adb shell setprop pm.dexopt.install extract` (after `adb root`) saves most of the installation time.
- Telegram's own strings come from its server, so they are English in such a test. That is not a bug.

## Decisions

| Decision | Why |
|---|---|
| Amount of text is set in characters, not messages | messages differ in length a hundredfold; the count is only a safeguard. In a summary of many chats it is a limit too: 40 chats, 100 messages of each |
| What does not fit into one request is read in up to four groups at the same time: `MessageGroups` divides the messages by time, `GroupReader` asks for notes about each (`GroupQueue` decides what is asked when) and then for one answer. Only a long chat, a question about the channels and a digest about one topic, never on the phone; and a digest in the background only with a provider that reads several at once, because its job has about ten minutes | one request took the newest or the best ones and left out the rest. A digest of many chats is several requests anyway, and a model on the phone reads one after another |
| People have the same names in every group (`SummaryPrompt.Chat.getNames`), and an answer about nothing counts only if every group has been read; otherwise it is an error, and another try reads only what is missing | two people with one name would swap in the notes; "nothing has been found" was told when a group had failed |
| The notes keep the numbers of the messages, and a number that no note has given is removed from the answer (`GroupReader.check`) | the last request does not see the messages: a wrong number would be a link to something else |
| A provider that asks to wait is asked one group at a time after the pause, up to 65 seconds; a longer limit is told at once. Two failures of the connection in a row end it, if nothing has been read | the free limits are for a minute; nobody waits for an hour before an open window |
| How many posts are found in the channels for an answer depends on the same setting as the amount of text: the `VOLUME_...` arrays of `SummaryPrompt` | one setting for the price of a request |
| A search that has not given all (a slice of a larger `count`) makes `PostSearch` search the time in up to 12 parts, and then go up to 3 times further back before the first part that is still cut (`TimeParts`). A question about "now", or about what is new in more than a week, is not split | Telegram gives the 100 newest posts of a search: of a shelling of three days that would be its last hours |
| The parts share the places in the prompt. In a part the oldest post goes first (in the last part the newest), then what the most channels have written about, and the others are from all its time. Copies are looked for in every part on its own | with the newest ones first the beginning was found but not read, and the same alert of three days was one post |
| A copy is the same news of another channel (`TextCopies.group`). What channels write again and again is a template, like an alert: then, and always up to 12 words, only the same words within an hour are a copy | most of a series of alerts and all-clears was left out, and similar alerts of two towns were joined |
| Four posts of up to 350 characters take one place (`PostPlaces`) | a question about alerts needs all of them. An alert with its instructions has up to 345 characters, the all-clear is shorter: with a lower limit the all-clears pushed out the alerts |
| The posts that the most searches have found go first whatever their time is, a third as many as there are places, and several days of one question ("the last Fridays") get the same | the answer to a question about one fact was lost among the other posts of its part, and one loud day took the places of the others |
| Under an answer about channels and a digest about one thing stands how many of the found posts have been read and from which time. It says "more than" when Telegram still has others | the user has to know that the answer is not about everything |
| A summary is kept in memory for a day and made again only on request; a daily digest also survives a restart | it costs money or minutes, and people come back to it from a message |
| The user's own messages are only context in summaries and digests (`Entry.aside`): a model gets them to understand the replies, but does not tell about them, they do not count as popular, and a chat with nothing else is left out. Questions about a chat use them like any other | the user knows what they have written |
| What went wrong stays in sight under a summary (`warning`), anything else about it scrolls at the end of the text (`note`) | the notes took the room of the text on a phone |
| Back, a swipe down and a tap outside fold a window of the AI, only the cross closes it | an answer costs money or minutes. An empty window, or one with only a message, just closes |
| At most 5 folded windows, and they are gone after a restart of the app | the bar is shared with the mini apps, and the texts of chats are not written to the storage |
| The bar names the chat of a window, but not of a chat with protected content, and never tells words of messages | it is seen on every screen. The card in the stack does show the text, except of protected chats: the user opens the stack |
| The time of a question ("yesterday", "the last Fridays") comes from the request that chooses the words, with a calendar made by the app in it. "Now" is counted by the app: 3 hours, then 12, a day, a week until there are 5 messages. A digest of every day or week takes no time from its text | no other request is needed. Models count weekdays wrong and take "now" for the whole day. A digest "about the weekend" would lose the posts of the other days |
| A question to the channels without a subject ("what is going on now") is not searched: the newest posts of up to 40 channels are read (`NewestPosts`), of the last day and then of the last week; the model is asked for its plan once only, the same request would be paid twice. With a subject and "now" the newest posts of the last 3 hours are looked through by the same words | words like "now" find posts that have nothing to do with it |
| If the words have found fewer than five posts, up to three searches are made by the main word alone (`FewerWords.getMain`) | posts say "air alert" and "all clear" in many ways, but the main word is always there |
| How often something happened is counted as events: the start and the all-clear are one, and the answer says until what hour there are data and whether the posts name the town | the number of the posts was taken for the number of the alerts |
| A question goes to the internet only after a tap, and the text that is sent is shown and can be changed before; the town goes along only if it is marked there, and the extra instructions of the user if there are any | it must be seen that nothing of the chats goes there |
| The extra instructions stand at the end of every prompt that writes a summary, a digest, an answer or an explanation. Where the user asks about something (also in a digest about one thing) the rule goes with them that this comes first (`AiPrompts.withInstructions`), and the notes of one group of messages do not get them. Nor do translation, transcription, alerts and the search for words | one like "leave out politics" is meant for summaries: the notes for a question about politics would be empty |
| For an answer or an explanation a model on the phone gets only the first whole sentences of them, 300 characters at most, and none if the found messages would have no room then | the whole question has about 3000 tokens there |
| `\W` and `\b` are not used where a word can be Cyrillic | on Android they know all letters, in the unit tests only Latin ones: a test passes and the phone does something else |
| "Find in channels and groups" looks into public groups at once, into closed ones only if the user has marked them, never into private chats or groups that forbid copying | anybody can read a public group; people in a closed one write for each other |
| Groups are searched for single words, in Ukrainian and Russian, and the messages under a hit are read with it | a question and its answers in a group seldom have two words of a search together, and the advice stands in the replies |
| Only the model chosen for groups reads them, and it gets "member 3" instead of a name (`Entry.alias`, one number for a person in all the groups of a question); the list of sources in the app shows the names | the members have not agreed to be read by a service. What they write in the texts themselves does get there, the settings say so |
| Before the first search in groups the whole list of blocked people is loaded (`GroupSearch.loadBlocked`), and without it the groups are not read | Telegram itself keeps only its beginning |
| "Now" makes the time short for the channels, not for the groups (`SearchPlan.getGroupTimes`) | the news of this morning are old, the advice of last month is not |
| A model sees one of the same posts, with "(also in 11 other channels)" (`Entry.copies`) | the others would take the place of different posts, but how many write about something is a part of the answer |
| A phone number of an answer that is in none of the messages read is replaced (`PhoneNumbers`, which compares the digits only, so another way to write it is the same number) | a model can make up or mix digits, and somebody would call a stranger |
| Another time for a question is only for this question, the time in the menu of the window is for the next ones too | a search in last week would otherwise go on unnoticed |
| The languages of the channels are found on the phone, with the model of ML Kit that is in the app anyway. A language counts for a channel if at least half of its last posts are in it, and for the search if it does for a tenth of the channels and for three at least | no text leaves the phone, and a joke in Japanese or one Japanese channel does not add searches. Every language takes searches of its own |
| The answer is made from the originals and never from a translation of the posts | another request would cost more and lose words. The answer is in the language of the summaries in any case |
| A question about a post looks into the other channels by itself, about another message only after a tap on "Search channels" | a post is news, and what a person writes in a group is not looked for elsewhere unasked |
| The other channels are searched for a message only if the model of its chat is on the phone or is the one that the settings give to channels | the user has chosen who gets which chats |
| The same request that names the words for the chat names those for the channels; a model on the phone gets two | no other request is needed, and a small model mixes up eight lines |
| Posts are looked for from three days before a message to three days after it. For a long story the model gives one or two phrases that find nothing else, they are searched for in all the time and get at most a third of the places | usual words would bring the posts of years about anything |
| Searches in the channels are two words long. If one of three words finds fewer than three posts, its pairs are searched for, at most 12 searches more in a round; without a time and for a digest only while there are fewer than ten posts, and a digest that has found nothing asks for other words at first. What only the pairs have found takes the places that are left, never from a protected chat, does not stand for a copy that the words of the model have found, and says nothing about how long "now" is, whether the time is divided and how many posts there are | the search of Telegram wants all the words, cuts endings off as Russian ones (so «міст» does not find «мосту», nor «Київ» «Києві», «Одеса» «Одесі», «Киев» «Киеве») and knows no synonyms: measured on the pages of public channels, `t.me/s/<channel>?q=`. Two usual words find much by chance |
| For a question about "now" the other channels are searched for a week and then for what `SearchPlan.getNow` leaves of it; if there is nothing, from the message up to now | the last news of a long story can be older than a day |
| If the model has little room, posts become shorter instead of fewer (`SummaryPrompt.fit`), and the window tells when none has got in | a model on the phone has room for one whole post or for none |
| A window becomes protected from copying only when a protected post has got to the model, and it says so | one of thirty posts that are found by chance would lock it for nothing |
| An answer of one model is not given to another one in the cloud as an earlier answer | it can retell channels that the other one must not get |
| A search in all the channels does not wait when Telegram asks for it (`RequestFlagDoNotWaitFloodWait`), the answer is made from what is found | the app would stand still for minutes without a word |
| After such a refusal the next question is told at once how long to wait (`SearchPause`), before it asks a model for the words | the request would be paid for, and nobody could look for its words |
| Up to four chats of a digest are loaded at the same time, and up to three searches are made at once in one chat | one after another the chats of a digest took minutes, and the background has only ten |
| Removing a question and clearing the conversation do not ask, but can be undone. Asking again keeps the old answer until there is a new one | nothing is lost by a wrong tap or without a connection |
| Models on the phone summarize many chats one by one, without topics | their context is too small to compare chats |
| Gemini Nano makes no digest in the background | AICore answers only while the app is on the screen. A downloaded model does it instead; without one a notification offers to make it |
| The alarm of a digest is inexact on Android 12 and newer | an exact one needs a permission. A late digest for a set time covers the delay too; one more than 6 hours late is left out |
| A scheduled digest with nothing to tell stays silent | an empty notification every day is noise |
| Alerts match words on the phone. A model turns the wish of the user into these words, and reads what was found only if this is on | fast, private and free; the test on old messages shows why a post was taken or left out |
| A cloud model is always told the time zone of the user, a model on the phone only when the messages name another one. The difference to other zones is counted for the date of each message, and only for zones that are named; rates are told only when the messages or the question name a currency. In a digest that is posted to a chat the converted time names the place, because other people read it | a prompt stays short, and a model that is given rates begins to convert everything. The model does the arithmetic, so a small one can be wrong |
| Rates are those of the National Bank of Ukraine, once a day | no key, and the request is the same for everybody: it tells nothing about the chats |
| Fast decisions are only a help: alerts (`Watcher.decide`) and the choice of found messages (`ChatSearch.judge`, `PostSearch.judge`) go on in their usual way when there is no answer | the services are new and can fail or refuse. Who decides is a setting of every type of chats, apart from the main model: with a model on the phone and a service for the decisions the screen says who gets the texts. A secret chat goes to no service (`Decisions.isAllowed`). When the message of one chat is judged next to posts of channels, both types have to have the same choice (`isAllowedWithPosts`): otherwise a service would get texts that the user has not let it have |
| How long a model thinks is a setting of every type of chats. What is not the answer itself (the words of a search, the check of an alert) has one level for all, "low" (`Target.forHelp`), and so has the translation | these need no long thoughts, and they are paid for like the answer. A model that refuses a level is asked with the next one, and that is remembered until the app is closed |
| A question to a service begins with what the next one has too: the messages or the article, then the time, the earlier questions and the question. Claude has to be told how much of it comes again (`stable`), the others find it out. A model on the phone gets the earlier questions first | the repeated beginning costs a tenth or less, and a small model forgets the messages behind a long end. Claude takes a quarter more for what it keeps, so the summary of an article, which mostly stays the only request, is not marked |
| The minute is not in the key of a kept answer (`Part.getQuestion`) | the same summary was paid for again a minute later |
| OpenRouter begins with its free router, and a free model is never replaced by a paid one (`OpenRouter.canBeReplaced`). "Show only free ones" is only a filter of the list | a paid answer costs money unnoticed; a paid model that the user has chosen by name stays chosen |
| An error of OpenRouter can come with the code 200, in the answer or in one of its choices. A free model that is busy is asked once more after the time that it names, a paid one never by itself | the free ones are busy most of the day, and a second paid request could be paid twice |
| At least 5 found messages stay, whatever the decisions say about them; of the posts that only pairs of words have found, only the useful ones, unless nothing else is found | what is left out by mistake cannot be answered from |
| One request of a fast decision is about one text | posts in one request could speak for each other, and a post inside of a question would stand where the instructions are |
| The versions of the decision models are fixed in `DecisionProtocol` | another version answers with other numbers, and a threshold is chosen for these |
| A model on the phone tells a probability without new libraries: `Session.runTextScoring` of LiteRT-LM | the model is there already. A new session for each question and both words in one call: a second call would see the first word, and Qwen mixes up the copies of a session |
| Search for the original never spends stars | only Telegram's free tries are used |
| The version code is upstream's, the number of the build is shown apart | Telegram gets the version code, and a smaller one would not install over the previous build |
| Releases are encrypted, the last 3 are kept | the APK holds `API_HASH`; details are in the workflow file |

The key of the updates is made from `APK_PASSWORD` and the name of the repository. After a change of either the installed apps cannot open the next build: it is installed by hand once, from the `.7z` of the release, and the build says so in a warning.

Losing the signing keystore means that no new build installs over the present one. GitHub does not give secrets back, so its owner needs a copy.

## Not checked on a real phone or account

- the look of the windows of the AI: the drags with a real finger, the animation of folding, the dark theme, large letters, TalkBack
- the time of a question as real models understand it, above all those on the phone
- the search in the other channels for a question about a message: whether real models name good words for it, above all the phrases for a long story, and how many searches in a row Telegram allows
- the languages of real channels
- a long event in real channels: whether the `count` of Telegram is right, and how 20 searches in a row go
- folding of the windows of the AI: with the keyboard, with the gestures of Android, together with real mini apps, with Gemini Nano (it stops when the app leaves the screen)
- the folders in the share window: search, topics of a forum, the keyboard, the dark windows of a call, of a photo and of a story
- times of other zones and sums in other currencies in the answers of real models
- fast decisions: not one real request to Jev, Gemini or OpenAI has been made, they follow the documentation, so whether the thresholds are right is not known; on the phone the probability has been tried only with the desktop version of the library
- the chat picker, the "AI" item with its second page in the menu of the chat list, and the split AI settings
- "Summarize a period" from the menus of the chat list and of a folder
- a daily digest that runs late in the background (only unit tests)
- a digest by topics and by subject with real answers of the providers, and one posted to a chat
- "Translate" hidden for a caption selected in the full-screen viewer of a secret chat
- the new icon in the status bar, in the introduction and on Android 6 and 7 (drawn from the files only)

Remove a line when it has been checked.

## Ideas that were put off

- a condition of the user's own for "Check with AI" in post alerts
- pictures made by a model, through an API key
