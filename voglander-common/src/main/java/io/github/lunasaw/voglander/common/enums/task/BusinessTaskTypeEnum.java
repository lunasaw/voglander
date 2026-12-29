package io.github.lunasaw.voglander.common.enums.task;

/** Reserved stable business-task type codes. Handlers may add future codes without changing persistence. */
public enum BusinessTaskTypeEnum {
    IMAGE_COLLECTION,
    DATA_EXPORT,
    DATA_IMPORT,
    AI_ANALYSIS,
    /** Continuous ZLM snapshot and vision plugin runtime. */
    VISION_PIPELINE,
    TEST
}
