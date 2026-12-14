import android.databinding.tool.ext.capitalizeUS
import com.github.kr328.golang.GolangBuildTask
import com.github.kr328.golang.GolangPlugin

plugins {
    kotlin("android")
    id("com.android.library")
    id("kotlinx-serialization")
    id("golang-android")
}

val golangSource = file("src/main/golang/native")

golang {
    sourceSets {
        create("alpha") {
            tags.set(listOf("foss","with_gvisor","cmfa"))
            srcDir.set(file("src/foss/golang"))
        }
        create("meta") {
            tags.set(listOf("foss","with_gvisor","cmfa"))
            srcDir.set(file("src/foss/golang"))
        }
        all {
            fileName.set("libclash.so")
            packageName.set("cfa/native")
        }
    }
}

android {
    productFlavors {
        all {
            externalNativeBuild {
                cmake {
                    arguments("-DGO_SOURCE:STRING=${golangSource}")
                    arguments("-DGO_OUTPUT:STRING=${GolangPlugin.outputDirOf(project, null, null)}")
                    arguments("-DFLAVOR_NAME:STRING=$name")
                }
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
}

dependencies {
    implementation(project(":common"))

    implementation(libs.androidx.core)
    implementation(libs.kotlin.coroutine)
    implementation(libs.kotlin.serialization.json)
}

afterEvaluate {
    val skipExistingGolang = (project.findProperty("skipExistingGolang") as? String)?.toBoolean() == true
    tasks.withType(GolangBuildTask::class.java).forEach { task ->
        task.inputs.dir(golangSource)
        task.inputs.property("stripGoDebugTag", true)
        if (skipExistingGolang) {
            task.onlyIf {
                val cmd = task.commandLine
                val oIdx = cmd.indexOf("-o")
                val soFile = if (oIdx >= 0 && oIdx + 1 < cmd.size) File(cmd[oIdx + 1]) else null
                val hFile = soFile?.parentFile?.let { File(it, "libclash.h") }
                val cached = soFile != null && hFile != null &&
                    soFile.exists() && soFile.length() > 0L &&
                    hFile.exists() && hFile.length() > 0L
                if (cached) {
                    println("GolangBuildTask ${task.name}: reusing cached ${soFile!!.absolutePath}")
                }
                !cached
            }
        }
        task.doFirst {
            val original = task.commandLine
            val tagsIdx = original.indexOf("-tags")
            if (tagsIdx >= 0 && tagsIdx + 1 < original.size) {
                val filteredTags = original[tagsIdx + 1]
                    .split(",")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && it != "debug" }
                    .joinToString(",")
                val updated = original.toMutableList()
                updated[tagsIdx + 1] = filteredTags
                task.commandLine = updated
                println("GolangBuildTask ${task.name}: using -tags $filteredTags")
            }
        }
    }
}

val abis = listOf("arm64-v8a" to "Arm64V8a", "armeabi-v7a" to "ArmeabiV7a", "x86" to "X86", "x86_64" to "X8664")

androidComponents.onVariants { variant ->
    val cmakeName = if (variant.buildType == "debug") "Debug" else "RelWithDebInfo"

    abis.forEach { (abi, goAbi) ->
        tasks.configureEach {
            if (name.startsWith("buildCMake$cmakeName[$abi]")) {
                dependsOn("externalGolangBuild${variant.name.capitalizeUS()}$goAbi")
                println("Set up dependency: $name -> externalGolangBuild${variant.name.capitalizeUS()}$goAbi")
            }
        }
    }
}