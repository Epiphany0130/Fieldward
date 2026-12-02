package com.fieldward.realtime;

/** Single-frame setup suggestions. Only these categories leave the browser. */
public enum LocalCallFraming {
    UNASSESSED("肩部构图未评估。"),
    FRAMED("采样时双肩均在画面内，肩线未见明显倾斜。"),
    EDGE("采样时肩部靠近画面边缘，可稍微后移或调整机位，为双肩留出空间。"),
    TILTED("采样时画面中的肩线明显倾斜，可先确认机位是否水平。");

    private final String advice;
    LocalCallFraming(String advice) { this.advice = advice; }
    public String suggestion() { return advice; }
    static LocalCallFraming assessedOrUnknown(LocalCallFraming framing) {
        return framing == null ? UNASSESSED : framing;
    }
}
