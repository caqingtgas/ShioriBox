#include <vulkan/vulkan.h>

#include <jni.h>
#include <dlfcn.h>
#include <android/log.h>
#include <sys/stat.h>
#include <unistd.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <fcntl.h>
#include <android/api-level.h>
#include "../adrenotools/include/adrenotools/driver.h"

#define LOG_TAG "ShioriVulkan"
#define printf(...) __android_log_print(ANDROID_LOG_DEBUG, LOG_TAG, __VA_ARGS__)

typedef struct {
    void *vulkan_handle;
    VkInstance instance;
    VkPhysicalDevice physicalDevice;
    PFN_vkGetPhysicalDeviceProperties getPhysicalDeviceProperties;
    PFN_vkEnumerateDeviceExtensionProperties enumerateDeviceExtensionProperties;
    PFN_vkEnumeratePhysicalDevices enumeratePhysicalDevices;
    PFN_vkDestroyInstance destroyInstance;
} VulkanProbe;

static void cleanup_probe(VulkanProbe *probe) {
    if (!probe) return;
    if (probe->instance != VK_NULL_HANDLE && probe->destroyInstance != NULL) {
        probe->destroyInstance(probe->instance, NULL);
        probe->instance = VK_NULL_HANDLE;
    }
    if (probe->vulkan_handle != NULL) {
        dlclose(probe->vulkan_handle);
        probe->vulkan_handle = NULL;
    }
}

static void init_original_vulkan(VulkanProbe *probe) {
    probe->vulkan_handle = dlopen("/system/lib64/libvulkan.so", RTLD_LOCAL | RTLD_NOW);
}

static VkResult create_instance(VulkanProbe *probe, jstring driverName, JNIEnv *env, jobject context) {
    (void)driverName;
    (void)env;
    (void)context;
    memset(probe, 0, sizeof(*probe));
    probe->instance = VK_NULL_HANDLE;
    probe->physicalDevice = VK_NULL_HANDLE;

    /*
     * ShioriBox probes system Vulkan cleanly; custom Adrenotools Turnip loading
     * is performed inside the Wine/DXVK runtime path when a Turnip driver pack
     * is explicitly installed and selected.
     */
    init_original_vulkan(probe);
    if (!probe->vulkan_handle)
        return VK_ERROR_INITIALIZATION_FAILED;

    PFN_vkGetInstanceProcAddr gip = (PFN_vkGetInstanceProcAddr)dlsym(probe->vulkan_handle, "vkGetInstanceProcAddr");
    PFN_vkCreateInstance createInstance = (PFN_vkCreateInstance)dlsym(probe->vulkan_handle, "vkCreateInstance");
    PFN_vkEnumerateInstanceVersion enumerateInstanceVersion = (PFN_vkEnumerateInstanceVersion)dlsym(probe->vulkan_handle, "vkEnumerateInstanceVersion");

    if (!gip || !createInstance || !enumerateInstanceVersion) {
        cleanup_probe(probe);
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    int apiLevel = android_get_device_api_level();

    VkApplicationInfo app_info = {};
    app_info.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    app_info.pApplicationName = "ShioriBox";
    app_info.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    app_info.pEngineName = "ShioriBox";
    app_info.engineVersion = VK_MAKE_VERSION(1, 0, 0);
    if (apiLevel > 32)
        app_info.apiVersion = VK_API_VERSION_1_0;
    else
        enumerateInstanceVersion(&app_info.apiVersion);

    VkInstanceCreateInfo create_info = {};
    create_info.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    create_info.pNext = NULL;
    create_info.flags = 0;
    create_info.pApplicationInfo = &app_info;
    create_info.enabledLayerCount = 0;
    create_info.enabledExtensionCount = 0;

    VkResult result = createInstance(&create_info, NULL, &probe->instance);
    if (result != VK_SUCCESS) {
        cleanup_probe(probe);
        return result;
    }

    probe->getPhysicalDeviceProperties = (PFN_vkGetPhysicalDeviceProperties)gip(probe->instance, "vkGetPhysicalDeviceProperties");
    probe->destroyInstance = (PFN_vkDestroyInstance)gip(probe->instance, "vkDestroyInstance");
    probe->enumerateDeviceExtensionProperties = (PFN_vkEnumerateDeviceExtensionProperties)gip(probe->instance, "vkEnumerateDeviceExtensionProperties");
    probe->enumeratePhysicalDevices = (PFN_vkEnumeratePhysicalDevices)gip(probe->instance, "vkEnumeratePhysicalDevices");

    if (!probe->getPhysicalDeviceProperties || !probe->destroyInstance ||
        !probe->enumerateDeviceExtensionProperties || !probe->enumeratePhysicalDevices) {
        cleanup_probe(probe);
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    return VK_SUCCESS;
}

static VkResult enumerate_physical_devices(VulkanProbe *probe) {
    uint32_t deviceCount = 0;
    VkResult result = probe->enumeratePhysicalDevices(probe->instance, &deviceCount, NULL);
    if (result != VK_SUCCESS)
        return result;
    if (deviceCount < 1)
        return VK_ERROR_INITIALIZATION_FAILED;

    VkPhysicalDevice *pdevices = (VkPhysicalDevice *)malloc(sizeof(VkPhysicalDevice) * deviceCount);
    if (!pdevices)
        return VK_ERROR_OUT_OF_HOST_MEMORY;

    result = probe->enumeratePhysicalDevices(probe->instance, &deviceCount, pdevices);
    if (result == VK_SUCCESS && deviceCount > 0) {
        probe->physicalDevice = pdevices[0];
    }
    free(pdevices);

    if (result != VK_SUCCESS)
        return result;
    if (probe->physicalDevice == VK_NULL_HANDLE)
        return VK_ERROR_INITIALIZATION_FAILED;

    return VK_SUCCESS;
}

JNIEXPORT jstring JNICALL
Java_com_winlator_cmod_core_GPUInformation_getVulkanVersion(JNIEnv *env, jclass obj, jstring driverName, jobject context) {
    (void)obj;
    VulkanProbe probe;
    VkPhysicalDeviceProperties props = {};

    if (create_instance(&probe, driverName, env, context) != VK_SUCCESS) {
        printf("Failed to create Vulkan instance");
        return (*env)->NewStringUTF(env, "Unknown");
    }

    if (enumerate_physical_devices(&probe) != VK_SUCCESS) {
        printf("Failed to query physical devices");
        cleanup_probe(&probe);
        return (*env)->NewStringUTF(env, "Unknown");
    }

    probe.getPhysicalDeviceProperties(probe.physicalDevice, &props);
    char driverVersion[64];
    snprintf(
        driverVersion,
        sizeof(driverVersion),
        "%u.%u.%u",
        VK_VERSION_MAJOR(props.apiVersion),
        VK_VERSION_MINOR(props.apiVersion),
        VK_VERSION_PATCH(props.apiVersion)
    );

    cleanup_probe(&probe);
    return (*env)->NewStringUTF(env, driverVersion);
}

JNIEXPORT jint JNICALL
Java_com_winlator_cmod_core_GPUInformation_getVendorID(JNIEnv *env, jclass obj, jstring driverName, jobject context) {
    (void)obj;
    VulkanProbe probe;
    VkPhysicalDeviceProperties props = {};

    if (create_instance(&probe, driverName, env, context) != VK_SUCCESS) {
        printf("Failed to create Vulkan instance");
        return 0;
    }

    if (enumerate_physical_devices(&probe) != VK_SUCCESS) {
        printf("Failed to query physical devices");
        cleanup_probe(&probe);
        return 0;
    }

    probe.getPhysicalDeviceProperties(probe.physicalDevice, &props);
    uint32_t vendorID = props.vendorID;

    cleanup_probe(&probe);
    return (jint)vendorID;
}

JNIEXPORT jstring JNICALL
Java_com_winlator_cmod_core_GPUInformation_getRenderer(JNIEnv *env, jclass obj, jstring driverName, jobject context) {
    (void)obj;
    VulkanProbe probe;
    VkPhysicalDeviceProperties props = {};

    if (create_instance(&probe, driverName, env, context) != VK_SUCCESS) {
        printf("Failed to create Vulkan instance");
        return (*env)->NewStringUTF(env, "Unknown");
    }

    if (enumerate_physical_devices(&probe) != VK_SUCCESS) {
        printf("Failed to query physical devices");
        cleanup_probe(&probe);
        return (*env)->NewStringUTF(env, "Unknown");
    }

    probe.getPhysicalDeviceProperties(probe.physicalDevice, &props);
    char renderer[VK_MAX_PHYSICAL_DEVICE_NAME_SIZE + 1];
    snprintf(renderer, sizeof(renderer), "%s", props.deviceName);

    cleanup_probe(&probe);
    return (*env)->NewStringUTF(env, renderer);
}

JNIEXPORT jobjectArray JNICALL
Java_com_winlator_cmod_core_GPUInformation_enumerateExtensions(JNIEnv *env, jclass obj, jstring driverName, jobject context) {
    (void)obj;
    jclass stringClass = (*env)->FindClass(env, "java/lang/String");
    if (!stringClass) return NULL;

    VulkanProbe probe;
    if (create_instance(&probe, driverName, env, context) != VK_SUCCESS) {
        printf("Failed to create Vulkan instance");
        return (*env)->NewObjectArray(env, 0, stringClass, NULL);
    }

    if (enumerate_physical_devices(&probe) != VK_SUCCESS) {
        printf("Failed to query physical devices");
        cleanup_probe(&probe);
        return (*env)->NewObjectArray(env, 0, stringClass, NULL);
    }

    uint32_t extensionCount = 0;
    VkResult result = probe.enumerateDeviceExtensionProperties(probe.physicalDevice, NULL, &extensionCount, NULL);
    if (result != VK_SUCCESS || extensionCount < 1) {
        printf("Failed to query extension count");
        cleanup_probe(&probe);
        return (*env)->NewObjectArray(env, 0, stringClass, NULL);
    }

    VkExtensionProperties *extensionProperties =
        (VkExtensionProperties *)malloc(sizeof(VkExtensionProperties) * extensionCount);
    if (!extensionProperties) {
        cleanup_probe(&probe);
        return (*env)->NewObjectArray(env, 0, stringClass, NULL);
    }

    result = probe.enumerateDeviceExtensionProperties(probe.physicalDevice, NULL, &extensionCount, extensionProperties);
    if (result != VK_SUCCESS) {
        printf("Failed to query extensions");
        free(extensionProperties);
        cleanup_probe(&probe);
        return (*env)->NewObjectArray(env, 0, stringClass, NULL);
    }

    jobjectArray extensions = (*env)->NewObjectArray(env, (jsize)extensionCount, stringClass, NULL);
    if (extensions != NULL) {
        for (uint32_t i = 0; i < extensionCount; i++) {
            jstring extName = (*env)->NewStringUTF(env, extensionProperties[i].extensionName);
            if (extName != NULL) {
                (*env)->SetObjectArrayElement(env, extensions, (jsize)i, extName);
                (*env)->DeleteLocalRef(env, extName);
            }
        }
    }

    free(extensionProperties);
    cleanup_probe(&probe);
    return extensions;
}
