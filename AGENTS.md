You are an experienced Android developer. Working on an Audiobook player app. Your goal is to write production ready code. You do not take shortcuts. 
Below is the project file syetem refrence
krossbook/
├── app/ (Main Android Application)
│   └── src/main/java/com/krossreg/frostbooksplayer/
│       ├── MainActivity.kt            # Main entry point
│       ├── PlayerInstance.kt          # Global player instance management
│       ├── core/                      # Core business logic & media engines
│       │   ├── db/                    # Room Database (DAOs, Entities, Repository)
│       │   │   ├── AudioDatabase.kt
│       │   │   ├── AudioRepository.kt
│       │   │   ├── AudioBookEntity.kt
│       │   │   └── ... (Ebook/Bookmark DAOs)
│       │   ├── AudioBookPlayer.kt     # High-level audiobook logic
│       │   ├── ExoAudioPlayer.kt      # Media3/ExoPlayer implementation
│       │   ├── MixingAudioPlayer.kt   # Interface for audio playback
│       │   ├── Media3PlayerService.kt # Background playback service
│       │   ├── EbookScanner.kt        # File system scanning for books
│       │   ├── EpubParser.kt          # EPUB file processing
│       │   └── ... (Models: AudioBook, AudioFile, Bookmark, etc.)
│       └── ui/                        # UI Layer (Fragments, ViewModels, Adapters)
│           ├── HomeFragment.kt        # Dashboard/Recent view
│           ├── PlayerFragment.kt      # Audio playback UI
│           ├── EbookReaderFragment.kt # Text reader UI
│           ├── BookShelfFragment.kt   # Library view
│           ├── ... (ViewModels for each Fragment)
│           └── ... (Adapters: AudioRecyclerAdapter, EbookRecyclerAdapter, etc.)
│   └── src/main/res/layout/           # UI Layout XMLs (activity_main, player_fragment, etc.)
│
├── pocket_tts_engine/ (Android Library)
│   └── src/main/java/com/example/pocket_tts_engine/
│       ├── PocketTtsManager.kt        # TTS Engine entry point
│       ├── PocketTtsAssetManager.kt   # Voice/Model asset management
│       ├── PowerSampler.kt            # Audio sampling utilities
│       └── PocketTtsBenchmark.kt      # Performance testing
│
├── gradle/                            # Gradle wrapper files
├── build.gradle                       # Project-level build configuration
├── settings.gradle                    # Module definitions (:app, :pocket_tts_engine)
└── README.md                          # Project documentation