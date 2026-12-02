# 本地视频练习的肩部构图建议

首次方向诊断和模拟面试在 VIDEO 模式取一帧，最长边限制为 640 像素。浏览器绘制该帧后立即关闭摄像头，麦克风继续服务通话。照明分类和肩部构图使用同一帧。知识点通话使用原有本机预览。电话模式只申请麦克风权限。

浏览器按需从应用自己的源加载 MediaPipe Tasks Vision 0.10.21 的非 SIMD WASM 和 Pose Landmarker Lite float16 第 1 版。四份未修改的运行文件和模型合计 15,568,256 字节。仓库测试核对四份文件的 SHA-256，工作线程另外在推理前核对模型 SHA-256。模型加载、一次推理与分类全部发生在工作线程，超时上限 5.5 秒。客户端关闭工作线程和帧缓冲，只传送两个枚举。分发许可文本和固定版本来源在 [vendor/NOTICE.txt](../../../web/public/pose/vendor/NOTICE.txt)。[官方模型说明、分发许可与哈希](https://huggingface.co/litert-community/MediaPipe-PoseLandmarker-Lite)

| 画面条件 | 报告反馈 |
| --- | --- |
| 单人、头部和双肩均在画面内，三个点的可见度均达到 0.75，两肩横向间距至少为画面宽度的 10% | 双肩入镜，继续检查画面边缘和肩线 |
| 任一肩部在距边缘 6% 的范围内 | 提示留出空间 |
| 双肩在安全边距内，按原始宽高换算的肩线偏离水平超过 15° | 提示检查机位是否水平 |
| 缺少可靠点、目标过小、多人、无人体、运行库或模型不可用、超时 | 肩部构图未评估 |

阈值只用于保守的单帧拍摄建议。模型对低置信度的点不作判断。报告只持久化文字和分类，摄像头画面、人体关键点和人脸特征均不离开设备。能力证据、岗位匹配输入及计费沿用音频流程。

## 复核

浏览器集成测试使用真实 Chrome、隔离 PostgreSQL、真实工作台和本地合成通话。默认 Chrome 视频设备覆盖无人体情况。使用可识别的公开视频样本时，可将测试设备替换为固定 Y4M。参考图仅存在临时目录。

```sh
curl -fLsS https://storage.googleapis.com/mediapipe-assets/pose.jpg -o /tmp/fieldward-pose-reference.jpg
ffmpeg -loop 1 -i /tmp/fieldward-pose-reference.jpg -vf crop=450:420:275:110 -t 1 -pix_fmt yuv420p /tmp/fieldward-pose-reference.y4m
cd api
FIELDWARD_POSE_REFERENCE_CAMERA=/tmp/fieldward-pose-reference.y4m mvn -Dfieldward.browser-product=true '-Dtest=ProductDiagnosisBrowserTest#studentRetriesDeniedCameraAndCompletesVideoInterviewWithLightingAdvice+studentChoosesVideoDiagnosisAndReadsLightingAdviceInTheReport' test
```

桌面及手机视窗的诊断报告、模拟面试面经均通过“采样时双肩均在画面内”的断言。Chrome 独立单帧检查用时 514 毫秒，空白画面在 421 毫秒后返回“未评估”。模型请求返回 503 时，同一张原可识别的参考图也返回“未评估”。在 PostgreSQL 验收中逐一写入四种构图结果，岗位市场的个人分析结果保持 50%，后续能力证据变更仍会使该缓存失效。这里的手机覆盖使用桌面 Chrome 的移动视窗。不同手机硬件、浏览器和光线下的准确率尚未测量。
