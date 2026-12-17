# Android NDK · Android.mk · NDK29/API24 · 原算法的本地调色板计算
LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := freedom_emoji
LOCAL_SRC_FILES := emoji_palette.cpp
LOCAL_CPPFLAGS := -std=c++17 -O3 -fexceptions -fvisibility=hidden -fwrapv
LOCAL_LDFLAGS := -Wl,-z,max-page-size=16384
include $(BUILD_SHARED_LIBRARY)
