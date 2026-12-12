package com.sf12.rr3tool

internal object NativeBridge {
    init {
        System.loadLibrary("monkeytool_android")
    }

    external fun nativeStatus(): String

    external fun nativeOpenDataAsText(fileName: String, original: ByteArray): String?

    external fun nativeBuildEditedData(fileName: String, editedText: String, original: ByteArray): ByteArray?

    external fun nativeGetDataEditError(): String

    external fun nativeCreateRr3TransformStream(): Long

    external fun nativeTransformRr3Chunk(handle: Long, chunk: ByteArray, length: Int): Boolean

    external fun nativeFreeRr3TransformStream(handle: Long)

    external fun nativeTransformRr3Data(input: ByteArray): ByteArray?

    external fun nativeGetRr3TransformError(): String

    external fun nativeInspectRr3Car(input: ByteArray): String

    external fun nativeSetRr3CarField(input: ByteArray, key: String, value: String): ByteArray?

    external fun nativeBuildRr3CarEditorPackage(
        assetRoot: String,
        assetPaths: Array<String>,
        input: ByteArray,
        carPath: String,
        fieldKeys: Array<String>,
        fieldValues: Array<String>,
        outputRoot: String
    ): String

    external fun nativeGetRr3CarError(): String

    external fun nativeInspectRr3Liveries(input: ByteArray): String

    external fun nativeInspectRr3LiveryStringTable(input: ByteArray): String

    external fun nativeInspectRr3PaintLabels(
        customPaints: ByteArray,
        customPaintPacks: ByteArray,
        gameText: ByteArray,
        englishText: ByteArray
    ): String

    external fun nativeUpdateRr3PaintLabels(
        gameText: ByteArray,
        englishText: ByteArray,
        keys: Array<String>,
        values: Array<String>
    ): String

    external fun nativeUpdateRr3Livery(
        input: ByteArray,
        liveryIndex: Int,
        display: String,
        swatch: String,
        logo: String,
        arms: String,
        driver: String,
        flag: Int,
        red: Int,
        green: Int,
        blue: Int,
        meshes: IntArray,
        materials: IntArray
    ): ByteArray?

    external fun nativeReplaceRr3Texture(
        assetPath: String,
        original: ByteArray,
        image: ByteArray
    ): ByteArray?

    external fun nativeUpdateRr3AssetList(
        assetList: ByteArray,
        assetPath: String,
        updatedAsset: ByteArray
    ): ByteArray?

    external fun nativeAddRr3Livery(
        carFolder: String,
        assetPaths: Array<String>,
        sourcePaths: Array<String>,
        outputDirectory: String,
        liveryName: String,
        templateIndex: Int,
        red: Int,
        green: Int,
        blue: Int
    ): String

    external fun nativeInspectRr3Career(input: ByteArray): String

    external fun nativeInspectRr3CareerFile(plainPath: String): String
    external fun nativeInspectRr3CareerTierFile(plainPath: String, seriesId: Int, tierId: Int): String

    external fun nativeExportRr3CareerText(plainPath: String, textPath: String): String

    external fun nativeBuildRr3CareerText(plainPath: String, textPath: String, outputPath: String): String

    external fun nativeInspectRr3Track(input: ByteArray): String

    /** RC4-decodes RR3's version-6 track AI data and validates its header. */
    external fun nativeDecodeRr3TrackAi(input: ByteArray): ByteArray?

    /** Renders a track-folder minimap M3G into a top-down PNG preview. */
    external fun nativeRenderRr3TrackMinimap(input: ByteArray, width: Int, height: Int): ByteArray?

    /** Inspects a JSR-184 / RR3 M3G vehicle model and reports its mesh/UV structure. */
    external fun nativeInspectRr3M3g(input: ByteArray): String

    /** Renders the textured 3D vehicle view. The nullable image argument remains for legacy callers. */
    external fun nativeRenderRr3M3gPreview(
        input: ByteArray,
        uvWireframe: ByteArray?,
        width: Int,
        height: Int
    ): ByteArray?

    /** Builds a standalone UV triangle atlas directly from M3G mesh UVs and indices. */
    external fun nativeRenderRr3M3gUvAtlas(input: ByteArray, width: Int, height: Int): ByteArray?

    external fun nativeBuildRr3SeriesPackage(
        assetRoot: String, assetPaths: Array<String>, seriesId: Int, templateId: Int,
        title: String, description: String, outputRoot: String
    ): String

    external fun nativeHideRr3SeriesPackage(
        assetRoot: String, assetPaths: Array<String>, seriesId: Int, outputRoot: String
    ): String

    external fun nativeEditRr3CareerTierPackage(
        assetRoot: String,
        assetPaths: Array<String>,
        seriesId: Int,
        tierId: Int,
        templateTierId: Int,
        operation: String,
        name: String,
        display: String,
        outputRoot: String
    ): String

    external fun nativeEditRr3CareerMenuNodePackage(
        assetRoot: String,
        assetPaths: Array<String>,
        superGroupIndex: Int,
        nodePath: String,
        templateNodePath: String,
        operation: String,
        name: String,
        flavour: String,
        outputRoot: String
    ): String

    external fun nativeEditRr3CareerHubFieldPackage(
        assetRoot: String,
        assetPaths: Array<String>,
        superGroupIndex: Int,
        nodePath: String,
        section: Int,
        fieldIndex: Int,
        value: String,
        outputRoot: String
    ): String

    external fun nativeLinkRr3CareerSeriesMenuPackage(
        assetRoot: String,
        assetPaths: Array<String>,
        superGroupIndex: Int,
        nodePath: String,
        seriesId: Int,
        hubListIndex: Int,
        cardTemplateSeriesId: Int,
        replaceHubContent: Boolean,
        outputRoot: String
    ): String

    external fun nativeDeleteRr3CareerSeriesPackage(
        assetRoot: String,
        assetPaths: Array<String>,
        seriesId: Int,
        outputRoot: String
    ): String

    /** Adds one event to a tier, or removes it by ID when eventId is non-negative. */
    external fun nativeEditRr3CareerEventPackage(
        assetRoot: String,
        assetPaths: Array<String>,
        seriesId: Int,
        tierId: Int,
        eventId: Int,
        eventType: Int,
        track: String,
        laps: Int,
        fame: Int,
        reward: Int,
        outputRoot: String
    ): String

    external fun nativeBuildRr3TrackPackage(
        assetRoot: String, assetPaths: Array<String>, donor: String, name: String,
        location: String, country: String, timeLabel: String, outputRoot: String
    ): String

    external fun nativeRenameRr3TrackPackage(
        assetRoot: String, assetPaths: Array<String>, trackPath: String, name: String, outputRoot: String
    ): String

    external fun nativeUnwrapRr3Asset(fileName: String, input: ByteArray): ByteArray?

    external fun nativeConvertRr3Audio(fileName: String, input: ByteArray): ByteArray?

    external fun nativeInspectRr3AudioBank(input: ByteArray): String

    external fun nativeInspectRr3Points(input: ByteArray): String

    external fun nativeCreateRr3CarPackage(
        assetRoot: String, assetPaths: Array<String>, donor: String, folder: String,
        make: String, makeKey: String, model: String, outputRoot: String,
        exteriorModelPath: String, interiorModelPath: String
    ): String

    external fun nativeRemoveRr3CarRegistries(
        carData: ByteArray,
        cardesc: ByteArray,
        appearances: ByteArray,
        damage: ByteArray,
        suspension: ByteArray,
        assetList: ByteArray,
        modelFolder: String
    ): String

    /** Lists installed cars from RR3's cardesc and appearance registries. */
    external fun nativeInspectRr3CarCatalogue(
        assetPaths: Array<String>,
        assetData: Array<ByteArray>
    ): String

    external fun nativeUpdateRr3Points(
        input: ByteArray,
        names: Array<String>,
        positions: FloatArray,
        bases: FloatArray
    ): ByteArray?

    external fun nativeWrapRr3PointsZ(input: ByteArray): ByteArray?

    external fun nativeGetRr3PointsError(): String

    external fun nativeGetRr3AudioError(): String

    external fun nativeTransformRr3Text(input: ByteArray): ByteArray?

    external fun nativeRr3TextIsPlain(input: ByteArray): Boolean

    /** Detects a plain or encrypted RR3 text file from a small prefix only. */
    external fun nativeRr3TextFileIsPlain(path: String): Boolean

    /** Streams the RR3 text cipher from one file to another without loading it into a ByteArray. */
    external fun nativeTransformRr3TextFile(inputPath: String, outputPath: String): Long

    external fun nativeInspectRr3Save(savePath: String, keysPath: String): String

    external fun nativeCalibrateRr3Save(
        savePath: String,
        keysPath: String,
        hiddenIndex: Int,
        displayedValue: String
    ): String

    external fun nativeSetRr3SaveField(
        savePath: String,
        keysPath: String,
        fieldName: String,
        value: String
    ): String
}
