[简体中文](README.md) | [English](README_EN.md)

# CraftEngine API Stubs

This directory contains only the public signatures used by the optional module. They were written against public CraftEngine types from 26.9.1 through 26.12. They contain no implementation and are never packaged into the plugin JAR.

The stubs allow the plugin to compile without CraftEngine installed. When `plugin/build.ps1` finds a real CraftEngine artifact in the Gradle cache, it compiles against and tests with the real classes again.
