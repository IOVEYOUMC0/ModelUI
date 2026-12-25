# 导入模型

把 `.bbmodel`、`.geo.json`、PNG 和动画 JSON 放到本目录第一层，然后重新运行：

```powershell
python -X utf8 pack/make_pack.py
```

转换报告会写入 `models-report.json`。个人模型和构建产物默认不会提交到 Git。
