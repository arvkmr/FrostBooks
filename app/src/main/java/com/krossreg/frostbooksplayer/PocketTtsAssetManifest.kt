package com.krossreg.frostbooksplayer

/**
 * Pinned content hashes and sizes for every asset [PocketTtsAssetManager] downloads.
 *
 * The downloaded ONNX graphs are handed straight to native ONNX Runtime, so their bytes are
 * verified against these hashes before they are accepted. The sizes also let the app refuse a
 * download up front when the device does not have room for it, instead of failing part-way.
 *
 * GENERATED FILE -- do not edit by hand. Regenerate after publishing a new model revision:
 *     python3 tools/regenerate_pocket_tts_manifest.py
 */
object PocketTtsAssetManifest {

    /**
     * Immutable commit in the model repository. Downloading from `main` would let the bytes
     * change underneath an already-published release, which is exactly what the hashes exist
     * to prevent.
     */
    const val REVISION = "34ab731a24fa3c1aed4716ba8b91d653fce930fd"

    data class RemoteAsset(val sha256: String, val sizeBytes: Long)

    /** Keyed by `PocketTtsLanguage.modelPath`, then by file name. */
    private val models: Map<String, Map<String, RemoteAsset>> = mapOf(
        "english_2026-04" to mapOf(
            "bos_before_voice.npy" to RemoteAsset("f46edf4f7007b7ba4ea58831f49d003e59e167b4641c44bb3addfe9231a780b1", 4224L),
            "bundle.json" to RemoteAsset("bab643150f437f37df080a710520ff39ed9ebd9a339f8ebdc739f7eddfc28b3f", 24381L),
            "flow_lm_flow_int8.onnx" to RemoteAsset("3dd781ee5abee9e195320bf0106bebd6372a852b3b36352524ee78b40554635d", 9962530L),
            "flow_lm_main_int8.onnx" to RemoteAsset("f9bd8106b79a0192c1c43399ab938fb24900a95c1c599870d75a884e99000116", 76341079L),
            "mimi_decoder_int8.onnx" to RemoteAsset("3630450a3297a101792a6ac66619ebc70ab916b265e6220c2afaef8b1673f925", 22684077L),
            "mimi_encoder_int8.onnx" to RemoteAsset("abb46f1ad0b83c3840fe38c3652ab0eda7d1d97a63f1953bbbff5d04d8f4c855", 20779616L),
            "text_conditioner_int8.onnx" to RemoteAsset("24c0642bff11a4e1435c004d0c2aa6c68e093fadfa35f0f0dba849ac67f25ac3", 16388384L),
            "tokenizer.model" to RemoteAsset("d461765ae179566678c93091c5fa6f2984c31bbe990bf1aa62d92c64d91bc3f6", 59339L),
        ),
        "french_24l" to mapOf(
            "bos_before_voice.npy" to RemoteAsset("5759269802d691d49481b8e06d6a5649da85ea01135e270bd7641e3b091c7237", 4224L),
            "bundle.json" to RemoteAsset("8a5fe6c59985e3ccb5a6ccb1ffb2e84ac08488c5bfa704053618851436741427", 42235L),
            "flow_lm_flow_int8.onnx" to RemoteAsset("d340c549d5a1e0e7b88a0fb26fcae53c3b76486872f4418398a395bb1bc88701", 9962530L),
            "flow_lm_main_int8.onnx" to RemoteAsset("6130a6b98fae175147d82752263e250fb7b8483c1ef5373753ad335c16f4a129", 305144125L),
            "mimi_decoder_int8.onnx" to RemoteAsset("b329ff3de3aa95455d2dee1cf371943dec269dd8711008017501ca129cb18d8c", 22684077L),
            "mimi_encoder_int8.onnx" to RemoteAsset("f661fcb2dbf321e763368b48bdc7d6978ea972642f18091ed51f7917ea05cd1b", 20779616L),
            "text_conditioner_int8.onnx" to RemoteAsset("bc74572507e07d9a9fe5d6950552eea79e49b5c503ba268820db9c5fc39f859a", 16388384L),
            "tokenizer.model" to RemoteAsset("521c85bdb2da10618f4be52021ed1cb2a7a6299b040708487f133193f7b305e2", 60173L),
        ),
        "german_24l" to mapOf(
            "bos_before_voice.npy" to RemoteAsset("51c947a558eb09aadb7b5e0b6e18f1246d257af44b943bbac1b75decb718d67c", 4224L),
            "bundle.json" to RemoteAsset("505ba8dcbe57cf1a094dbfd59a40b6cc6883e3e20d3ddf5c41fbd946ab74da5d", 42238L),
            "flow_lm_flow_int8.onnx" to RemoteAsset("2b0eb8381c49672ac1050c50221db02033b5dc6c346ab45c67bd05344257f06c", 9962530L),
            "flow_lm_main_int8.onnx" to RemoteAsset("3d9661a01a08619e612e00ae2f12232390171c6436750448e35ed754c72c1d68", 305144125L),
            "mimi_decoder_int8.onnx" to RemoteAsset("3fe868810d66fa0c26bb3ae0d5ee65cae83028c0fe83398bcf3d96478f68083b", 22684077L),
            "mimi_encoder_int8.onnx" to RemoteAsset("9c235c292b5e89ac0c28fb1f024ea2083c71f888328985e7bb5daa46182a95c3", 20779616L),
            "text_conditioner_int8.onnx" to RemoteAsset("e1e93583d26d131599465dbc88657c7e5b349f66b24bd5a96b3dbe88a64b8c38", 16388384L),
            "tokenizer.model" to RemoteAsset("389079b9c67cd17ff1c565d53bc695df390b4ca8abf2300947e659585edd9d2a", 59837L),
        ),
        "italian_24l" to mapOf(
            "bos_before_voice.npy" to RemoteAsset("deced13188657a3543766500639e33271fd368b0f324bded9f9e615d42a23407", 4224L),
            "bundle.json" to RemoteAsset("4b7fd6f191cd1f48a8459833a390a1e2ad59bc284fa11e518bcdb64f36fb95d1", 42241L),
            "flow_lm_flow_int8.onnx" to RemoteAsset("21b2bec2f9ae4323fc545a0c7ffb274bdfa925a699fd304ed03aba53e4ca9129", 9962530L),
            "flow_lm_main_int8.onnx" to RemoteAsset("8c7b0dc076e6bed28d88fa7ca20e74e63418e9e7ad21b86d2558e48211c811d4", 305144125L),
            "mimi_decoder_int8.onnx" to RemoteAsset("f120bc5cddca9514c511f128786f5d9e6e6893b067faae5e30f5b2bd5643aa03", 22684077L),
            "mimi_encoder_int8.onnx" to RemoteAsset("9f45bdf936a6d5ae508e2d012ef863b8bd6dc67a938ed1a2d41d22def426ed0d", 20779616L),
            "text_conditioner_int8.onnx" to RemoteAsset("e3113c92b9e8344ca22f523cc36effdb685598b607a100f5b5f4cbd765462fe3", 16388384L),
            "tokenizer.model" to RemoteAsset("6583b974a11b90e14d8a4c8e9c43f06c3861b9ede6e5023a4c27ab5a3a7d4c39", 60078L),
        ),
        "portuguese_24l" to mapOf(
            "bos_before_voice.npy" to RemoteAsset("449db3e61656aad9eaecbe1dd0a1f654db3842cd36ae8550df4602b95f56644a", 4224L),
            "bundle.json" to RemoteAsset("5bf5cf4b75d1848dd13c863d92d6c3a6e4521aac2799dab8f1162a1944e337b8", 42247L),
            "flow_lm_flow_int8.onnx" to RemoteAsset("53c50fc75f892687920c316513715bfbefbdb3b7642786e287c7971df53edb26", 9962530L),
            "flow_lm_main_int8.onnx" to RemoteAsset("6706505e9a576981087d05c98b3499c3ea7fc0209af556edf52fe0569273bb84", 305144125L),
            "mimi_decoder_int8.onnx" to RemoteAsset("691f89f074585c828914cecd5396e30e0e2a14dbfa4890bd1b5806d303daeb4e", 22684077L),
            "mimi_encoder_int8.onnx" to RemoteAsset("8a63c79d5233653d523bdc610ddc53d6335e5c98443f08632e26430633f17cf6", 20779616L),
            "text_conditioner_int8.onnx" to RemoteAsset("54b8eae9916d7213ac39fb13921c0d0c6de57a145d2236bfe840ea5ee47507dc", 16388384L),
            "tokenizer.model" to RemoteAsset("3aa51309c55f114771c156aaeb86f6fc325991364aa3c38af74aecf1cbd0fade", 60995L),
        ),
        "spanish_24l" to mapOf(
            "bos_before_voice.npy" to RemoteAsset("74e3cf820cb0fb0688e941215229028f300c7dbd8a4b6b3348b9f1cb6b57d370", 4224L),
            "bundle.json" to RemoteAsset("f556e75ddf5b2c3cde615aeb55625af97238cb55c90bf8a6fd9a03422c5048aa", 42241L),
            "flow_lm_flow_int8.onnx" to RemoteAsset("4cc630a8fc1d28e3b432349e492f5f81696aab88b1067b5282b15427fde19efe", 9962530L),
            "flow_lm_main_int8.onnx" to RemoteAsset("a37cc7c0ad34b0d79d8600dea55284b98564dce95c8a2761468a4db7be4b73f7", 305144125L),
            "mimi_decoder_int8.onnx" to RemoteAsset("309efd11b65c58cd176e554d09241f3e2c9aaabd8cbf74b8f01bdd3ec8f7d8e5", 22684077L),
            "mimi_encoder_int8.onnx" to RemoteAsset("146aaa643a59361c5ced78fdc4c34cfcfbcb59d7f3debddbb8ec0e50439cd59d", 20779616L),
            "text_conditioner_int8.onnx" to RemoteAsset("e1892e08e6cd6c71a4ff815b934b72cbf19ae72d811d20c1fd0df3c53096ead2", 16388384L),
            "tokenizer.model" to RemoteAsset("aac2b96478e3e3068712bd5c45dc196f84b7341ea72587c33a2094957f0c1b0c", 60895L),
        ),
    )

    /** Keyed by the remote file name used in `VoiceCatalog.wavUrl`. */
    private val voiceSources: Map<String, RemoteAsset> = mapOf(
        "Butter.wav" to RemoteAsset("b889e080eec3efa824bddaf875b4f531d75464f88128d08941ae648d9d3ade70", 480044L),
        "Selfie.wav" to RemoteAsset("076968c3122520f3412eb7090e8c1c3f75fe57be1e24a2f96465583d84c71e16", 480044L),
        "bill_boerst.wav" to RemoteAsset("be4815e4fb760ba1b78117545a260cce4a4c124c7657bc5c6127a0fef8ba661f", 955496L),
        "caro_davy.wav" to RemoteAsset("40c692c005a0268a7a5b6ebae348077d3dca6a86eb6b12bd36e343bbcd71b5f6", 743528L),
        "casual.wav" to RemoteAsset("46264e83cb99115c3d210260e029117566d9c64f20266d10daa78107759ede3e", 958542L),
        "common_voice_es_19762977-enhanced-v2.mp3" to RemoteAsset("6356583f82488185cc668a5c44e815d5c465b0078513318a37d3a17a496ffe3a", 77036L),
        "common_voice_it_36520747-enhanced-v2.mp3" to RemoteAsset("c1a6cc4eaba688010fc6792cb4cdd3435c2dac0a3b3003f37ec7ab03fd96e5c5", 59564L),
        "de-DE-juergen.mp3" to RemoteAsset("0438c0f2dd403f3a1d12b3b1865df630e4ac8b0e5c526466af27a8a64652f0f8", 80492L),
        "developpeuse-3.wav" to RemoteAsset("d14dc373ead723bc818d8970d271b876aa02833673cabd97aea859444a8cdc3a", 1282324L),
        "ex04-ex02_confused_001_channel1_499s.wav" to RemoteAsset("7f8a92c1b60040f93d82093099a456f0fa997c715065078800a8e95db60bea77", 960044L),
        "freeform_speech_01_enhanced.wav" to RemoteAsset("a5a00cb7dd838006bb43f6a9d0c505e79be7ddca9ef1e472d80191d22cb8a784", 640044L),
        "g-Vi8PgmSY0-enhanced-v2.wav" to RemoteAsset("f175b5bee6d89f13b1bb10e2a4de7ad8e4f0df59438c2b96ce4bcfc4bfe03dd6", 960078L),
        "p228_023_enhanced.wav" to RemoteAsset("0a6de25cf12bf1540beb85979f306a92be81fecc051c547c5395e7e5237a3856", 804630L),
        "p229_023_enhanced.wav" to RemoteAsset("309cf91a895830f15842b398f69a4962cb1f7e0bfab10e25dd27838e826c204b", 691416L),
        "p244_023_enhanced.wav" to RemoteAsset("5f07d4e2a3f20a15572aae885156b43ef3fc12ef3812996fd135680d9956448b", 674852L),
        "p254_023_enhanced.wav" to RemoteAsset("6b681a429198f16e378d53bccb08d06939da7b00144a7696111d4f8f76be7756", 639272L),
        "p259_023_enhanced.wav" to RemoteAsset("7aba504fe0b3b16478b69eb27ce6007e3cb42b0c1915b5f1c6a6024ae37d679b", 717182L),
        "p262_023_enhanced.wav" to RemoteAsset("a13c27fb47627b05223691a0ef2974358a18c886e6c2f9d2762ff1d02c20926b", 716330L),
        "p303_023_enhanced.wav" to RemoteAsset("60e3d26cdf2efdec5df712152c839928f4d5522821e6554ae11fd96c57ab1026", 823852L),
        "p315_023_enhanced.wav" to RemoteAsset("29a41f93bf5236e5b21501091d7774c255d5f3d4e62fa4f9fdf0a92a793c84ae", 642692L),
        "p333_023_enhanced.wav" to RemoteAsset("a35b0468382218e9f37a9a7494d1e4b74deaf18d7ced22265b4e325bb55c183f", 639084L),
        "p339_023_enhanced.wav" to RemoteAsset("2f12e7f155eb3118f55425394f1b049e5b1b67bdc9b3932c8ba4521420aeb84a", 759340L),
        "p360_023_enhanced.wav" to RemoteAsset("b6743e9195e5e3fd34fe9d1633ae93f7ffab787b249e45f6467d7d6f7a6ee6ad", 751140L),
        "p361_023_enhanced.wav" to RemoteAsset("396e7cbd066b0f3fb6d67fa26e7904076958239d736d4390f15b5fe88feb14cd", 671872L),
        "peter_yearsley.wav" to RemoteAsset("fbb3920fda7ae26a5a8b317ffcae1d55c0bd5d89d075205f5a52b1e924b83f51", 524448L),
        "stuart_bell.wav" to RemoteAsset("00c7baeb2fb7a8c1c6198e045b5e853a7ccc04002a51a09b4be3dd7c96994f73", 745776L),
    )

    fun model(modelPath: String, fileName: String): RemoteAsset? = models[modelPath]?.get(fileName)

    /** Total bytes a full model download for [modelPath] writes to disk. */
    fun modelDownloadBytes(modelPath: String): Long =
        models[modelPath]?.values?.sumOf { it.sizeBytes } ?: 0L

    fun voiceSource(remoteFileName: String): RemoteAsset? = voiceSources[remoteFileName]
}
