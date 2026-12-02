package com.fieldward.realtime;

public enum LocalCallLighting {
    DARK("本次采样画面整体偏暗，可增加前方照明。"),
    BRIGHT("本次采样画面整体偏亮，可降低灯光强度或曝光。"),
    BACKLIT("本次采样的画面中央比周围暗，可调整灯的位置并在前方补光。"),
    EVEN("本次采样未显示明显的过亮、过暗或中央偏暗。可在相同光线下继续练习。");
    private final String advice;
    LocalCallLighting(String advice) { this.advice=advice; }
    public String suggestion() { return "画面建议（单帧亮度）：" + advice; }
}
