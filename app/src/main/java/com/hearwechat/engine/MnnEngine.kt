package com.hearwechat.engine

import android.content.Context
import android.util.Log
import java.io.File

class MnnEngine(private val context: Context) {

    companion object {
        private const val TAG = "MnnEngine"

        init {
            try {
                System.loadLibrary("hearwechat_native")
            } catch (e: UnsatisfiedLinkError) {
                Log.w(TAG, "Native library not available yet, using stub mode", e)
            }
        }
    }

    private var nativeHandle: Long = 0L
    private var initialized = false
    private var nativeAvailable = true
    private var modelBundleDir: File? = null
    private var configPath: String? = null

    fun loadModelBundle(assetDirName: String, configFileName: String = "config.json"): Boolean {
        if (!nativeAvailable) {
            Log.w(TAG, "Skipping model bundle load because native layer is unavailable")
            return false
        }

        return try {
            val bundleDir = copyAssetDirectoryToInternalStorage(assetDirName) ?: return false
            val cfgFile = File(bundleDir, configFileName)
            if (!cfgFile.exists()) {
                Log.w(TAG, "Config file not found in model bundle: ${cfgFile.absolutePath}")
                return false
            }

            modelBundleDir = bundleDir
            configPath = cfgFile.absolutePath
            nativeHandle = nativeInit(cfgFile.absolutePath)
            initialized = nativeHandle != 0L
            Log.i(TAG, "Model bundle load result for $assetDirName: $initialized")
            initialized
        } catch (e: UnsatisfiedLinkError) {
            nativeAvailable = false
            Log.e(TAG, "Native init unavailable", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "Error loading model bundle $assetDirName", e)
            false
        }
    }

    fun runInference(imagePath: String, prompt: String): String? {
        if (!isReady()) {
            return null
        }

        return try {
            nativeRunInference(nativeHandle, imagePath, prompt)
        } catch (e: UnsatisfiedLinkError) {
            nativeAvailable = false
            Log.e(TAG, "Native image inference unavailable", e)
            null
        }
    }

    fun runTextInference(inputText: String): String? {
        if (!isReady()) {
            return null
        }

        return try {
            nativeRunTextInference(nativeHandle, inputText)
        } catch (e: UnsatisfiedLinkError) {
            nativeAvailable = false
            Log.e(TAG, "Native text inference unavailable", e)
            null
        }
    }

    fun release() {
        if (nativeHandle != 0L && nativeAvailable) {
            try {
                nativeRelease(nativeHandle)
            } catch (e: UnsatisfiedLinkError) {
                nativeAvailable = false
                Log.w(TAG, "Native release unavailable", e)
            }
        }
        nativeHandle = 0L
        initialized = false
    }

    fun isReady(): Boolean = initialized && nativeAvailable

    fun getModelBundleDir(): File? = modelBundleDir

    fun getConfigPath(): String? = configPath

    private fun copyAssetDirectoryToInternalStorage(assetDirName: String): File? {
        val targetDir = File(context.filesDir, assetDirName)
        return try {
            copyAssetDirectoryRecursive(assetDirName, targetDir)
            targetDir
        } catch (e: Exception) {
            Log.w(TAG, "Asset directory not available yet: $assetDirName", e)
            null
        }
    }

    private fun copyAssetDirectoryRecursive(assetPath: String, dest: File) {
        val children = context.assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            copyAssetToPath(assetPath, dest)
            return
        }

        if (!dest.exists()) {
            dest.mkdirs()
        }

        for (child in children) {
            copyAssetDirectoryRecursive("$assetPath/$child", File(dest, child))
        }
    }

    private fun copyAssetToPath(assetPath: String, dest: File) {
        if (dest.exists() && dest.length() > 0L) {
            return
        }

        dest.parentFile?.mkdirs()
        context.assets.open(assetPath).use { input ->
            dest.outputStream().use { output ->
                input.copyTo(output)
            }
        }
    }

    private external fun nativeInit(modelPath: String): Long

    private external fun nativeRunInference(
        handle: Long,
        imagePath: String,
        prompt: String
    ): String?

    private external fun nativeRunTextInference(
        handle: Long,
        inputText: String
    ): String?

    private external fun nativeRelease(handle: Long)
}
