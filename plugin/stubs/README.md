[简体中文](README.md) | [English](README_EN.md)

# CraftEngine 接口桩

只含可选模块用到的公开签名，由本项目按 26.9.1 至 26.12 的公开类型写成，没有实现，也不会进入插件 jar。
有了它们，没有 CraftEngine 也能编译插件。`plugin/build.ps1` 在 Gradle 缓存里找到真实的 CraftEngine 时，会用真实的类再测一次。
