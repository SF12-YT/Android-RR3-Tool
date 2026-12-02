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

    external fun nativeGetRr3CarError(): String

    external fun nativeInspectRr3Career(input: ByteArray): String

    external fun nativeInspectRr3CareerFile(plainPath: String): String

    external fun nativeExportRr3CareerText(plainPath: String, textPath: String): String

    external fun nativeBuildRr3CareerText(plainPath: String, textPath: String, outputPath: String): String

    external fun nativeInspectRr3Track(input: ByteArray): String

    external fun nativeUnwrapRr3Asset(fileName: String, input: ByteArray): ByteArray?

    external fun nativeConvertRr3Audio(fileName: String, input: ByteArray): ByteArray?

    external fun nativeGetRr3AudioError(): String

    external fun nativeTransformRr3Text(input: ByteArray): ByteArray?

    external fun nativeRr3TextIsPlain(input: ByteArray): Boolean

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

    external fun nativeRr3ViewerRelatedPaths(modelPath: String): Array<String>

    external fun nativeRr3ViewerLastError(): String

    external fun nativeCreateRr3ViewerModel(
        modelPath: String,
        modelData: ByteArray,
        pointsData: ByteArray,
        interiorPointsData: ByteArray,
        sharedModelData: ByteArray,
        interiorModelData: ByteArray,
        driverAnimData: ByteArray,
        wingAnimData: ByteArray,
        liveryData: ByteArray,
        assetPaths: Array<String>
    ): Long

    external fun nativeGetRr3ViewerTextures(handle: Long): Array<String>

    external fun nativeSetRr3ViewerTexture(handle: Long, path: String, data: ByteArray): Boolean

    external fun nativeRenderRr3Viewer(
        handle: Long,
        width: Int,
        height: Int,
        yaw: Float,
        pitch: Float,
        distanceScale: Float,
        panX: Float,
        panY: Float,
        kit: String,
        textured: Boolean
    ): ByteArray?

    external fun nativeGetRr3ViewerInfo(handle: Long): String

    external fun nativeDestroyRr3ViewerModel(handle: Long)
}
