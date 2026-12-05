LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)

LOCAL_MODULE := lilyco_kernel
LOCAL_SRC_FILES := kernel.c
# The kernel itself is dlopen'd at run time, so only libdl is needed here.
LOCAL_LDLIBS := -ldl -llog

include $(BUILD_SHARED_LIBRARY)
