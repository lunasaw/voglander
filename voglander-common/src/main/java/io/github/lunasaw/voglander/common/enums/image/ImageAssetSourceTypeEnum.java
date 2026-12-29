package io.github.lunasaw.voglander.common.enums.image;

/** Primary source of an image asset. */
public enum ImageAssetSourceTypeEnum {
    USER_UPLOAD,
    CAMERA_CAPTURE,
    EXTERNAL_IMPORT,
    /** A frame captured by the continuous vision runtime. */
    VISION_FRAME
}
