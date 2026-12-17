# 条码扫描（com.example.qrtool）

纯本地工具：生成二维码、相机扫码、从图片识别二维码。不上传任何内容。

- minSdk 24 / targetSdk 34
- 依赖：ZXing core 3.5.3（见 libs/zxing-core.jar，编译时随 dex 打进 APK）
- 签名：secrets/qrtool-release.keystore（别名 qrtoolrelease）
- 在线更新：dist/update.json（单文件自包含签名，RSA-SHA256）

## 扫码（1.0.21 起）
- 两级扫描：整幅帧快扫；认不出时把画面切 12 条横带，1 倍 + 2 倍双线性放大各扫一遍。
  设备铭牌那种很细的 CODE_128 必须靠这一层才认得出（整幅直接扫基本认不到）。
- 一维码只用一维读器解码，`both` 模式下二维码不再抢先返回，两类结果同帧合并。
- 一帧里认出多个码：冻结画面、把每个码框出来，点框选一个（照片里的多码同样适用）。
- 取景页常驻「拍照识别」（系统相机全分辨率，救急虚焦/极细码）、「手电筒」、点画面即对焦。

## 构建
```bash
./build.sh   # 产物 build/app-debug.apk（release 密钥已签）
```

## 发布
```bash
python3 publish/publish_ota.py 1.0.1 "更新说明\n第二行"
```
