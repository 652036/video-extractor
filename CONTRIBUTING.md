# 贡献指南

感谢你帮助改进 **video-extractor**。

## 项目范围

- 本项目**仅解析公开 UGC 视频**。
- **不接受**任何用于破解会员 / DRM、窃取登录态、钓鱼获取 Cookie 或 MITM 抓包微信视频号的 PR。
- **不要**虚构解析引擎，也不要在未经真实解析验证的情况下宣称支持某个站点。

## 本地开发

```bash
./start.sh
# 或手动启动
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements.txt
python -m uvicorn app.main:app --host 127.0.0.1 --port 8787
```

常用接口：`/`、`/api/health`、`/api/engines`、`/api/docs`。

## 提交 Pull Request

1. 从 `main` 分支拉取特性分支进行开发。
2. 保持改动聚焦，优先提交小而清晰的 PR。
3. 行为或限制发生变化时请同步更新中文文档（尤其是 `README.md`、`android/README.md` 和 `CHANGELOG.md`）。
4. 不要提交 `.venv/`、`downloads/`、`bin/lux`、个人 Cookie 文件或临时调试产物。
5. 填写 PR 说明。
6. 确保 CI 测试全部通过。

## 提交 Issue

请使用 Bug / 功能反馈模板，提供目标平台的链接格式（脱敏隐私参数）、`/api/health` 输出的引擎状态以及是否配置了 Cookie。涉及会员破解或绕过风控的请求将被直接关闭。

## 开源协议

提交贡献即表示你同意你的代码按照 Apache-2.0 协议（Copyright 2026 652036）开源。
