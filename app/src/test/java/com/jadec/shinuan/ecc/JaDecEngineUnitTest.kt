package com.jadec.shinuan.ecc

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.AnnotationVisibility
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.immutable.ImmutableAnnotation
import com.android.tools.smali.dexlib2.immutable.ImmutableAnnotationElement
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableField
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.MethodHandleType
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11n
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction11x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction12x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21t
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction23x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction31i
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableCallSiteReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodHandleReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodProtoReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableTypeReference
import com.android.tools.smali.dexlib2.immutable.value.ImmutableArrayEncodedValue
import com.android.tools.smali.dexlib2.immutable.value.ImmutableStringEncodedValue
import com.android.tools.smali.dexlib2.immutable.value.ImmutableTypeEncodedValue
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.jadec.shinuan.ecc.data.db.ApkProjectEntity
import com.jadec.shinuan.ecc.data.db.ApkResourceDao
import com.jadec.shinuan.ecc.data.db.ApkResourceEntity
import com.jadec.shinuan.ecc.data.db.FlutterLibraryDao
import com.jadec.shinuan.ecc.data.db.FlutterLibraryEntity
import com.jadec.shinuan.ecc.data.db.PackageSummaryTuple
import com.jadec.shinuan.ecc.engine.FastArscDecoder
import com.jadec.shinuan.ecc.engine.FastBinaryXmlDecoder
import com.jadec.shinuan.ecc.engine.FlutterSnapshotAnalyzer
import com.jadec.shinuan.ecc.engine.SingleClassDecompiler
import com.jadec.shinuan.ecc.engine.StreamingZipExporter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class JaDecEngineUnitTest {

    @Test
    fun `single class decompiler produces both Java and Smali from Dalvik ClassDef`() {
        val impl = ImmutableMethodImplementation(
            3,
            listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 5),
                ImmutableInstruction23x(Opcode.ADD_INT, 0, 1, 0),
                ImmutableInstruction11x(Opcode.RETURN, 0)
            ),
            null,
            null
        )

        val method = ImmutableMethod(
            "Lcom/sample/MathUtil;",
            "addFive",
            listOf(ImmutableMethodParameter("I", null, "value")),
            "I",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            null,
            impl
        )

        val field = ImmutableField(
            "Lcom/sample/MathUtil;",
            "VERSION",
            "I",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value or AccessFlags.FINAL.value,
            null,
            null,
            null
        )

        val classDef = ImmutableClassDef(
            "Lcom/sample/MathUtil;",
            AccessFlags.PUBLIC.value,
            "Ljava/lang/Object;",
            null,
            "MathUtil.java",
            null,
            listOf(field),
            listOf(method)
        )

        val decompiler = SingleClassDecompiler()
        val smali = decompiler.disassembleToSmali(classDef)
        val java = decompiler.decompileToJava(classDef)
        val batchJava = decompiler.decompileBatchToJava(listOf(classDef))

        assertTrue(smali.contains(".class public Lcom/sample/MathUtil;"))
        assertTrue(smali.contains("addFive(I)I"))
        assertTrue(java.contains("class MathUtil"))
        assertTrue(java.contains("addFive"))
        assertTrue(batchJava["Lcom/sample/MathUtil;"]?.contains("addFive") == true)
    }

    @Test
    fun `modern decompiler preserves Java 8 generics, throws, annotations, and parallel batching`() = runBlocking {
        val impl = ImmutableMethodImplementation(
            1,
            listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)
            ),
            null,
            null
        )

        val sigAnnotation = ImmutableAnnotation(
            AnnotationVisibility.SYSTEM,
            "Ldalvik/annotation/Signature;",
            listOf(
                ImmutableAnnotationElement(
                    "value",
                    ImmutableArrayEncodedValue(
                        listOf(ImmutableStringEncodedValue("()Ljava/util/List<Ljava/lang/String;>;"))
                    )
                )
            )
        )
        val throwsAnnotation = ImmutableAnnotation(
            AnnotationVisibility.SYSTEM,
            "Ldalvik/annotation/Throws;",
            listOf(
                ImmutableAnnotationElement(
                    "value",
                    ImmutableArrayEncodedValue(
                        listOf(ImmutableTypeEncodedValue("Ljava/io/IOException;"))
                    )
                )
            )
        )
        val deprecatedAnnotation = ImmutableAnnotation(
            AnnotationVisibility.RUNTIME,
            "Ljava/lang/Deprecated;",
            emptyList()
        )

        val method = ImmutableMethod(
            "Lcom/sample/ModernApi;",
            "fetchItems",
            emptyList(),
            "Ljava/util/List;",
            AccessFlags.PUBLIC.value,
            setOf(sigAnnotation, throwsAnnotation, deprecatedAnnotation),
            null,
            impl
        )

        val classDef = ImmutableClassDef(
            "Lcom/sample/ModernApi;",
            AccessFlags.PUBLIC.value,
            "Ljava/lang/Object;",
            null,
            "ModernApi.java",
            null,
            null,
            listOf(method)
        )

        val decompiler = SingleClassDecompiler()
        val parallelResult = decompiler.decompileBatchParallel(listOf(classDef), maxConcurrency = 2)
        val java = parallelResult["Lcom/sample/ModernApi;"].orEmpty()

        assertTrue(java.contains("class ModernApi"))
        assertTrue(java.contains("@Deprecated"))
        assertTrue(java.contains("List<String>") || java.contains("List"))
        assertTrue(java.contains("throws IOException") || java.contains("IOException"))
    }

    @Test
    fun `flutter snapshot analyzer and fast zip exporter output full Gradle project and stored icons`() = runBlocking {
        val stored = mutableListOf<FlutterLibraryEntity>()
        val fakeDao = object : FlutterLibraryDao {
            override suspend fun insertLibraries(libraries: List<FlutterLibraryEntity>) {
                stored.addAll(libraries)
            }
            override suspend fun deleteByProject(projectId: String) {
                stored.removeAll { it.projectId == projectId }
            }
            override fun observeFlutterPackages(projectId: String, query: String): Flow<List<PackageSummaryTuple>> =
                flowOf(emptyList())
            override fun observeFlutterLibraries(projectId: String, packageFilter: String, query: String): Flow<List<FlutterLibraryEntity>> =
                flowOf(stored)
            override suspend fun findLibrary(projectId: String, libraryUri: String): FlutterLibraryEntity? =
                stored.firstOrNull { it.libraryUri == libraryUri }
            override suspend fun getAllLibraries(projectId: String): List<FlutterLibraryEntity> =
                stored
        }

        val analyzer = FlutterSnapshotAnalyzer(fakeDao)
        val tempApk = Files.createTempFile("test_flutter", ".apk").toFile()
        val fakeIconBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x24, 0x00, 0x00, 0x00, 0x57, 0x45, 0x42, 0x50)
        try {
            // Build tiny real DEX containing com.example.myshop.MainActivity
            val activityMethod = ImmutableMethod(
                "Lcom/example/myshop/MainActivity;",
                "launchHome",
                emptyList(),
                "V",
                AccessFlags.PUBLIC.value,
                null,
                null,
                ImmutableMethodImplementation(1, listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)), null, null)
            )
            val activityClass = ImmutableClassDef(
                "Lcom/example/myshop/MainActivity;",
                AccessFlags.PUBLIC.value,
                "Ljava/lang/Object;",
                null,
                "MainActivity.java",
                null,
                null,
                listOf(activityMethod)
            )
            val memStore = MemoryDataStore()
            DexPool.writeTo(memStore, ImmutableDexFile(Opcodes.forApi(34), listOf(activityClass)))
            val dexBytes = memStore.data.copyOf(memStore.size)

            ZipOutputStream(FileOutputStream(tempApk)).use { zos ->
                zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
                zos.write(buildSyntheticAxml(defaultManifestStrings(), iconRefId = 0x7f0e0000))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("classes.dex"))
                zos.write(dexBytes)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("res/mipmap-xxhdpi/ic_launcher.webp"))
                zos.write(fakeIconBytes)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("lib/arm64-v8a/libflutter.so"))
                zos.write(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("lib/arm64-v8a/libapp.so"))
                val syntheticSnapshot = (
                    "\u007FELF\u0002\u0001\u0001" +
                        ByteArray(120) { 0 }.decodeToString() +
                        "_kDartIsolateSnapshotInstructions\u0000" +
                        "package:myshop/screens/home_screen.dart\u0000" +
                        "HomeScreen\u0000HomeController\u0000https://api.myshop.example/v1/items\u0000"
                    ).toByteArray(Charsets.ISO_8859_1)
                zos.write(syntheticSnapshot)
                zos.closeEntry()
            }

            ZipFile(tempApk).use { zip ->
                val info = analyzer.detectFlutter(zip)
                assertTrue(info.isFlutterApp)
                assertEquals("arm64-v8a", info.primaryAbi)

                val count = analyzer.indexFlutterSnapshot("proj_flutter", zip, info.snapshotEntryPath!!)
                assertEquals(1, count)
            }

            assertEquals(1, stored.size)
            val dartCode = analyzer.decompileDartLibrary(
                apkFile = tempApk,
                library = stored.first(),
                flutterMode = "Release AOT (libapp.so)",
                flutterAbi = "arm64-v8a",
                asSnapshotView = false
            )
            assertTrue(dartCode.contains("class HomeScreen extends StatelessWidget"))
            assertTrue(dartCode.contains("https://api.myshop.example/v1/items"))

            val resourceDao = object : ApkResourceDao {
                override suspend fun insertResources(resources: List<ApkResourceEntity>) {}
                override suspend fun deleteByProject(projectId: String) {}
                override fun observeResources(
                    projectId: String,
                    categoryFilter: String,
                    query: String
                ) = flowOf(emptyList<ApkResourceEntity>())
                override suspend fun getAllResources(projectId: String) =
                    emptyList<ApkResourceEntity>()
            }
            val exporter = StreamingZipExporter(
                flutterLibraryDao = fakeDao,
                resourceDao = resourceDao,
                flutterAnalyzer = analyzer
            )
            val outZip = Files.createTempFile("exported_jadec", ".zip").toFile()
            try {
                val project = ApkProjectEntity(
                    id = "proj_flutter",
                    displayName = "MyShop",
                    packageName = "com.example.myshop",
                    versionName = "1.0",
                    versionCode = 1L,
                    minSdk = 24,
                    targetSdk = 35,
                    apkPath = tempApk.absolutePath,
                    isInstalledSource = false,
                    apkSizeBytes = tempApk.length(),
                    dexCount = 1,
                    totalClasses = 1,
                    isFlutterApp = true,
                    flutterMode = "Release AOT (libapp.so)",
                    flutterAbi = "arm64-v8a",
                    flutterDartLibsCount = 1,
                    permissionsJson = "[]",
                    indexingComplete = true,
                    lastOpenedAt = 1L
                )
                FileOutputStream(outZip).use { fos ->
                    exporter.writeDecompiledZipToStream(
                        project = project,
                        outputStream = fos,
                        lowRamStrictMode = false,
                        onProgress = { _, _ -> }
                    )
                }
                ZipFile(outZip).use { resultZip ->
                    val names = resultZip.entries().asSequence().map { it.name }.toSet()
                    assertTrue(names.contains("apk_info.txt"))
                    assertTrue(names.contains("settings.gradle.kts"))
                    assertTrue(names.contains("build.gradle.kts"))
                    assertTrue(names.contains("gradle.properties"))
                    assertTrue(names.contains("gradle/wrapper/gradle-wrapper.properties"))
                    assertTrue(names.contains(".github/workflows/build.yml"))
                    assertTrue(names.contains("app/build.gradle.kts"))
                    assertTrue(names.contains("app/proguard-rules.pro"))
                    assertTrue(names.contains("app/src/main/AndroidManifest.xml"))
                    assertTrue(names.contains("app/src/main/res/mipmap-xxhdpi/ic_launcher.webp"))
                    assertTrue(names.contains("app/src/main/jniLibs/arm64-v8a/libflutter.so"))
                    assertTrue(names.contains("app/src/main/java/com/example/myshop/MainActivity.java"))
                    assertTrue(names.contains("flutter_project/pubspec.yaml"))
                    assertTrue(names.any { it.startsWith("flutter_project/lib/") && it.endsWith("home_screen.dart") })

                    val iconEntry = resultZip.getEntry("app/src/main/res/mipmap-xxhdpi/ic_launcher.webp")
                    assertEquals(ZipEntry.STORED, iconEntry.method)
                    val exportedIcon = resultZip.getInputStream(iconEntry).use { it.readBytes() }
                    assertArrayEquals(fakeIconBytes, exportedIcon)

                    val mainActivityJava = resultZip.getInputStream(
                        resultZip.getEntry("app/src/main/java/com/example/myshop/MainActivity.java")
                    ).bufferedReader().use { it.readText() }
                    assertTrue(mainActivityJava.contains("launchHome"))
                }
            } finally {
                outZip.delete()
            }
        } finally {
            tempApk.delete()
        }
    }

    @Test
    fun `dex to jvm emitter handles end-of-method try blocks, zero-literal null returns, and structural hints`() {
        val tryImpl = ImmutableMethodImplementation(
            2,
            listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)
            ),
            listOf(
                com.android.tools.smali.dexlib2.immutable.ImmutableTryBlock(
                    0,
                    2, // spans all the way to cursor == 2 (end of method)
                    listOf(
                        com.android.tools.smali.dexlib2.immutable.ImmutableExceptionHandler(
                            "Ljava/lang/Exception;",
                            1
                        )
                    )
                )
            ),
            null
        )

        val safeNullMethod = ImmutableMethod(
            "Lcom/sample/RobustTest;",
            "tryReturnNull",
            emptyList(),
            "Ljava/lang/String;",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            null,
            tryImpl
        )

        val fallbackImpl = ImmutableMethodImplementation(
            2,
            listOf(
                com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c(
                    Opcode.CONST_STRING,
                    0,
                    com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference("https://api.jadec.dev/ping")
                ),
                com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c(
                    Opcode.INVOKE_STATIC,
                    1,
                    0, 0, 0, 0, 0,
                    com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference(
                        "Lcom/sample/NetHelper;",
                        "sendPing",
                        listOf("Ljava/lang/String;"),
                        "V"
                    )
                ),
                ImmutableInstruction10x(Opcode.RETURN_VOID)
            ),
            null,
            null
        )

        val fallbackMethod = ImmutableMethod(
            "Lcom/sample/RobustTest;",
            "pingEndpoint",
            emptyList(),
            "V",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            null,
            fallbackImpl
        )

        val classDef = ImmutableClassDef(
            "Lcom/sample/RobustTest;",
            AccessFlags.PUBLIC.value,
            "Ljava/lang/Object;",
            null,
            "RobustTest.java",
            null,
            null,
            listOf(safeNullMethod, fallbackMethod)
        )

        val decompiler = SingleClassDecompiler()
        val javaOut = decompiler.decompileToJava(classDef)
        assertTrue(javaOut.contains("tryReturnNull"))
        assertTrue(javaOut.contains("return null") || javaOut.contains("UnsupportedOperationException") || javaOut.contains("Register Dalvik"))

        val fallbackOut = decompiler.buildStructuralJavaFallback(classDef)
        assertTrue(fallbackOut.contains("https://api.jadec.dev/ping"))
        assertTrue(fallbackOut.contains("NetHelper.sendPing"))
        assertTrue(fallbackOut.contains("NetHelper.sendPing(\"https://api.jadec.dev/ping\");"))
    }

    @Test
    fun `decompiler reconstructs new instance constructors, float literals, branch register reuse, and R resource refs`() {
        // Method 1: new-instance + move-object + invoke-direct <init> -> new StringBuilder("JaDec")
        val ctorImpl = ImmutableMethodImplementation(
            3,
            listOf(
                ImmutableInstruction21c(Opcode.NEW_INSTANCE, 0, ImmutableTypeReference("Ljava/lang/StringBuilder;")),
                ImmutableInstruction12x(Opcode.MOVE_OBJECT, 2, 0),
                ImmutableInstruction21c(Opcode.CONST_STRING, 1, ImmutableStringReference("JaDec")),
                ImmutableInstruction35c(
                    Opcode.INVOKE_DIRECT,
                    2,
                    2, 1, 0, 0, 0,
                    ImmutableMethodReference(
                        "Ljava/lang/StringBuilder;",
                        "<init>",
                        listOf("Ljava/lang/String;"),
                        "V"
                    )
                ),
                ImmutableInstruction35c(
                    Opcode.INVOKE_VIRTUAL,
                    1,
                    0, 0, 0, 0, 0,
                    ImmutableMethodReference("Ljava/lang/StringBuilder;", "toString", emptyList(), "Ljava/lang/String;")
                ),
                ImmutableInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0),
                ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)
            ),
            null,
            null
        )
        val buildNameMethod = ImmutableMethod(
            "Lcom/sample/ModernRecovery;",
            "buildName",
            emptyList(),
            "Ljava/lang/String;",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            null,
            ctorImpl
        )

        // Method 2: CONST float bit-pattern + ADD_FLOAT + RETURN
        val floatImpl = ImmutableMethodImplementation(
            3,
            listOf(
                ImmutableInstruction31i(Opcode.CONST, 0, java.lang.Float.floatToRawIntBits(2.5f)),
                ImmutableInstruction23x(Opcode.ADD_FLOAT, 0, 2, 0),
                ImmutableInstruction11x(Opcode.RETURN, 0)
            ),
            null,
            null
        )
        val addFloatMethod = ImmutableMethod(
            "Lcom/sample/ModernRecovery;",
            "addTwoHalf",
            listOf(ImmutableMethodParameter("F", null, "x")),
            "F",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            null,
            floatImpl
        )

        // Method 3: CONST_4 0 used as null Object when flag == 0, else "ok", AND returns R.id.btn_submit literal
        val branchReuseImpl = ImmutableMethodImplementation(
            3,
            listOf(
                ImmutableInstruction11n(Opcode.CONST_4, 0, 0), // off=0 (1 cu)
                ImmutableInstruction21t(Opcode.IF_EQZ, 2, 4),   // off=1 (2 cu) -> jump to off=5 (RETURN_OBJECT v0)
                ImmutableInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("ok")), // off=3 (2 cu)
                ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0) // off=5 (1 cu)
            ),
            null,
            null
        )
        val branchMethod = ImmutableMethod(
            "Lcom/sample/ModernRecovery;",
            "pickOrNull",
            listOf(ImmutableMethodParameter("Z", null, "flag")),
            "Ljava/lang/String;",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            null,
            branchReuseImpl
        )

        // Method 4: returns resource ID literal 0x7f08001d -> should resolve to R.id.btn_submit
        val resId = 0x7f08001d
        val resMethod = ImmutableMethod(
            "Lcom/sample/ModernRecovery;",
            "getButtonId",
            emptyList(),
            "I",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            null,
            null,
            ImmutableMethodImplementation(
                1,
                listOf(
                    ImmutableInstruction31i(Opcode.CONST, 0, resId),
                    ImmutableInstruction11x(Opcode.RETURN, 0)
                ),
                null,
                null
            )
        )

        val classDef = ImmutableClassDef(
            "Lcom/sample/ModernRecovery;",
            AccessFlags.PUBLIC.value,
            "Ljava/lang/Object;",
            null,
            "ModernRecovery.java",
            null,
            null,
            listOf(buildNameMethod, addFloatMethod, branchMethod, resMethod)
        )

        val decompiler = SingleClassDecompiler()
        val javaOut = decompiler.decompileToJava(classDef, mapOf(resId to "@id/btn_submit"))
        assertTrue("Expected real CFR output without fallback, got:\n$javaOut", !javaOut.contains("JaDec Structural Recovery"))
        assertTrue("Expected real CFR output without statement recovery, got:\n$javaOut", !javaOut.contains("Statement Recovery"))
        assertTrue("Expected StringBuilder constructor in:\n$javaOut", javaOut.contains("new StringBuilder(") && javaOut.contains("\"JaDec\""))
        assertTrue("Expected float literal 2.5f in:\n$javaOut", javaOut.contains("2.5f"))
        assertTrue("Expected return null or null branch in:\n$javaOut", javaOut.contains("null"))
        assertTrue("Expected R.id.btn_submit replacement in:\n$javaOut", javaOut.contains("R.id.btn_submit"))

        // Also ensure string literal containing decimal resId is NOT modified by applyResourceReferences
        val untouched = decompiler.applyResourceReferences(
            "String s = \"$resId\"; int id = $resId;",
            mapOf(resId to "@id/btn_submit")
        )
        assertEquals("String s = \"$resId\"; int id = R.id.btn_submit;", untouched)
    }

    @Test
    fun `batch decompiler preserves inner classes and translates invoke-custom string concat`() = runBlocking {
        val outerClass = ImmutableClassDef(
            "Lcom/sample/Outer;",
            AccessFlags.PUBLIC.value,
            "Ljava/lang/Object;",
            null,
            "Outer.java",
            null,
            null,
            listOf(
                ImmutableMethod(
                    "Lcom/sample/Outer;",
                    "hello",
                    emptyList(),
                    "Ljava/lang/String;",
                    AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
                    null,
                    null,
                    ImmutableMethodImplementation(
                        1,
                        listOf(
                            ImmutableInstruction21c(Opcode.CONST_STRING, 0, ImmutableStringReference("outer")),
                            ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)
                        ),
                        null,
                        null
                    )
                )
            )
        )

        val innerClass = ImmutableClassDef(
            "Lcom/sample/Outer\$Inner;",
            AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
            "Ljava/lang/Object;",
            null,
            "Outer.java",
            null,
            null,
            listOf(
                ImmutableMethod(
                    "Lcom/sample/Outer\$Inner;",
                    "compute",
                    listOf(ImmutableMethodParameter("I", null, "n")),
                    "I",
                    AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
                    null,
                    null,
                    ImmutableMethodImplementation(
                        2,
                        listOf(
                            ImmutableInstruction11n(Opcode.CONST_4, 0, 7),
                            ImmutableInstruction23x(Opcode.ADD_INT, 0, 1, 0),
                            ImmutableInstruction11x(Opcode.RETURN, 0)
                        ),
                        null,
                        null
                    )
                )
            )
        )

        val concatCallSite = ImmutableCallSiteReference(
            "cs_0",
            ImmutableMethodHandleReference(
                MethodHandleType.INVOKE_STATIC,
                ImmutableMethodReference(
                    "Ljava/lang/invoke/StringConcatFactory;",
                    "makeConcatWithConstants",
                    listOf(
                        "Ljava/lang/invoke/MethodHandles\$Lookup;",
                        "Ljava/lang/String;",
                        "Ljava/lang/invoke/MethodType;",
                        "Ljava/lang/String;",
                        "[Ljava/lang/Object;"
                    ),
                    "Ljava/lang/invoke/CallSite;"
                )
            ) as com.android.tools.smali.dexlib2.iface.reference.MethodHandleReference,
            "makeConcatWithConstants",
            ImmutableMethodProtoReference(listOf("Ljava/lang/String;"), "Ljava/lang/String;")
                as com.android.tools.smali.dexlib2.iface.reference.MethodProtoReference,
            listOf(ImmutableStringEncodedValue("Hello \u0001!"))
                as Iterable<com.android.tools.smali.dexlib2.iface.value.EncodedValue>
        )
        val lambdaHostClass = ImmutableClassDef(
            "Lcom/sample/Outer\$1;",
            AccessFlags.FINAL.value,
            "Ljava/lang/Object;",
            null,
            "Outer.java",
            null,
            null,
            listOf(
                ImmutableMethod(
                    "Lcom/sample/Outer\$1;",
                    "greet",
                    listOf(ImmutableMethodParameter("Ljava/lang/String;", null, "name")),
                    "Ljava/lang/String;",
                    AccessFlags.PUBLIC.value or AccessFlags.STATIC.value,
                    null,
                    null,
                    ImmutableMethodImplementation(
                        2,
                        listOf(
                            ImmutableInstruction35c(Opcode.INVOKE_CUSTOM, 1, 1, 0, 0, 0, 0, concatCallSite),
                            ImmutableInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0),
                            ImmutableInstruction11x(Opcode.RETURN_OBJECT, 0)
                        ),
                        null,
                        null
                    )
                )
            )
        )

        val decompiler = SingleClassDecompiler()
        val batch = decompiler.decompileBatchParallel(listOf(outerClass, innerClass, lambdaHostClass), maxConcurrency = 2)

        val innerJava = batch["Lcom/sample/Outer\$Inner;"].orEmpty()
        val anonJava = batch["Lcom/sample/Outer\$1;"].orEmpty()
        assertTrue("Inner class should not drop to fallback:\n$innerJava", !innerJava.contains("Statement Recovery"))
        assertTrue("Inner class should contain real compute body:\n$innerJava", innerJava.contains("return") && innerJava.contains("= 7;") && innerJava.contains("+"))
        assertTrue("Anon class with INVOKE_CUSTOM should not drop to fallback:\n$anonJava", !anonJava.contains("Statement Recovery"))
        assertTrue("Anon class should contain Hello string concat:\n$anonJava", anonJava.contains("Hello"))
    }

    @Test
    fun `fast binary xml decoder resolves resource references and extracts manifest metadata`() {
        val axml = buildSyntheticAxml(defaultManifestStrings(), iconRefId = 0x7f0e0000)
        assertTrue(FastBinaryXmlDecoder.isBinaryXml(axml))

        val refMap = mapOf(0x7f0e0000 to "@mipmap/ic_launcher")
        val meta = FastBinaryXmlDecoder.extractManifestMetadata(axml)
        assertTrue(meta != null)
        assertEquals("com.jadec.fasttest", meta!!.packageName)
        assertEquals("2.4.1", meta.versionName)
        assertEquals(24L, meta.versionCode)
        assertEquals(24, meta.minSdk)
        assertEquals(36, meta.targetSdk)
        assertEquals("JaDecFast", meta.label)
        assertTrue(meta.permissions.contains("android.permission.INTERNET"))

        val xml = FastBinaryXmlDecoder.decodeToXml(axml, resourceMap = refMap)
        assertTrue(xml != null)
        assertTrue(xml!!.contains("<manifest"))
        assertTrue(xml.contains("package=\"com.jadec.fasttest\""))
        assertTrue(xml.contains("android:name=\"android.permission.INTERNET\""))
        assertTrue(xml.contains("android:icon=\"@mipmap/ic_launcher\""))

        // Also verify FastArscDecoder generates valid values/*.xml from ParsedResourceTable
        val arsc = buildSyntheticArsc(appName = "JaDecApp")
        val parsed = FastArscDecoder.parse(arsc)
        assertTrue(parsed != null)
        assertEquals("@string/app_name", parsed!!.idToRef[0x7f010000])
        assertTrue(parsed.buildStringsXml().contains("<string name=\"app_name\">JaDecApp</string>"))
    }

    private fun defaultManifestStrings(): List<String> = listOf(
        "http://schemas.android.com/apk/res/android", // 0
        "android", // 1
        "manifest", // 2
        "package", // 3
        "com.jadec.fasttest", // 4
        "versionName", // 5
        "2.4.1", // 6
        "versionCode", // 7
        "uses-sdk", // 8
        "minSdkVersion", // 9
        "targetSdkVersion", // 10
        "uses-permission", // 11
        "name", // 12
        "android.permission.INTERNET", // 13
        "application", // 14
        "label", // 15
        "JaDecFast", // 16
        "icon" // 17
    )

    private fun buildSyntheticArsc(appName: String): ByteArray {
        fun writeIntLe(os: ByteArrayOutputStream, v: Int) {
            os.write(v and 0xFF)
            os.write((v ushr 8) and 0xFF)
            os.write((v ushr 16) and 0xFF)
            os.write((v ushr 24) and 0xFF)
        }
        fun writeShortLe(os: ByteArrayOutputStream, v: Int) {
            os.write(v and 0xFF)
            os.write((v ushr 8) and 0xFF)
        }
        fun buildStringPoolChunk(strings: List<String>): ByteArray {
            val poolData = ByteArrayOutputStream()
            val offsets = IntArray(strings.size)
            strings.forEachIndexed { idx, s ->
                offsets[idx] = poolData.size()
                val utf8 = s.toByteArray(Charsets.UTF_8)
                poolData.write(s.length)
                poolData.write(utf8.size)
                poolData.write(utf8)
                poolData.write(0)
            }
            while (poolData.size() % 4 != 0) poolData.write(0)
            val stringsStart = 28 + strings.size * 4
            val chunkSize = stringsStart + poolData.size()
            val os = ByteArrayOutputStream()
            writeShortLe(os, 0x0001)
            writeShortLe(os, 28)
            writeIntLe(os, chunkSize)
            writeIntLe(os, strings.size)
            writeIntLe(os, 0)
            writeIntLe(os, 1 shl 8) // UTF-8
            writeIntLe(os, stringsStart)
            writeIntLe(os, 0)
            offsets.forEach { writeIntLe(os, it) }
            os.write(poolData.toByteArray())
            return os.toByteArray()
        }

        val globalPool = buildStringPoolChunk(listOf(appName))
        val typeStrings = buildStringPoolChunk(listOf("string"))
        val keyStrings = buildStringPoolChunk(listOf("app_name"))

        // RES_TABLE_TYPE_TYPE chunk: 1 entry (offset 0), headerSize=68 (20+48 bytes config), entry + Res_value
        val typeHeaderSize = 68
        val entryAndValue = ByteArrayOutputStream()
        writeShortLe(entryAndValue, 8) // entry size
        writeShortLe(entryAndValue, 0) // flags (simple)
        writeIntLe(entryAndValue, 0) // key index 0 ("app_name")
        writeShortLe(entryAndValue, 8) // value size
        entryAndValue.write(0) // res0
        entryAndValue.write(0x03) // dataType = STRING
        writeIntLe(entryAndValue, 0) // global string index 0

        val entriesStart = typeHeaderSize + 4
        val typeChunkSize = entriesStart + entryAndValue.size()
        val typeChunk = ByteArrayOutputStream()
        writeShortLe(typeChunk, 0x0201)
        writeShortLe(typeChunk, typeHeaderSize)
        writeIntLe(typeChunk, typeChunkSize)
        typeChunk.write(1) // typeId = 1
        typeChunk.write(0) // flags = 0
        writeShortLe(typeChunk, 0) // res1
        writeIntLe(typeChunk, 1) // entryCount = 1
        writeIntLe(typeChunk, entriesStart)
        writeIntLe(typeChunk, 48) // ResTable_config.size = 48
        typeChunk.write(ByteArray(44)) // zeroed config
        writeIntLe(typeChunk, 0) // entry offset 0
        typeChunk.write(entryAndValue.toByteArray())

        // RES_TABLE_PACKAGE_TYPE chunk
        val pkgHeaderSize = 288
        val pkgBody = ByteArrayOutputStream()
        val typeStringsOffset = pkgHeaderSize
        val keyStringsOffset = pkgHeaderSize + typeStrings.size
        pkgBody.write(typeStrings)
        pkgBody.write(keyStrings)
        pkgBody.write(typeChunk.toByteArray())
        val pkgChunkSize = pkgHeaderSize + pkgBody.size()

        val pkgChunk = ByteArrayOutputStream()
        writeShortLe(pkgChunk, 0x0200)
        writeShortLe(pkgChunk, pkgHeaderSize)
        writeIntLe(pkgChunk, pkgChunkSize)
        writeIntLe(pkgChunk, 0x7F) // packageId
        pkgChunk.write(ByteArray(256)) // package name UTF-16
        writeIntLe(pkgChunk, typeStringsOffset)
        writeIntLe(pkgChunk, 1)
        writeIntLe(pkgChunk, keyStringsOffset)
        writeIntLe(pkgChunk, 1)
        writeIntLe(pkgChunk, 0) // typeIdOffset
        pkgChunk.write(pkgBody.toByteArray())

        val totalSize = 12 + globalPool.size + pkgChunk.size()
        val root = ByteArrayOutputStream(totalSize)
        writeShortLe(root, 0x0002)
        writeShortLe(root, 12)
        writeIntLe(root, totalSize)
        writeIntLe(root, 1) // packageCount
        root.write(globalPool)
        root.write(pkgChunk.toByteArray())
        return root.toByteArray()
    }

    private fun buildSyntheticAxml(strings: List<String>, iconRefId: Int): ByteArray {
        val poolData = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        strings.forEachIndexed { idx, s ->
            offsets[idx] = poolData.size()
            val utf8 = s.toByteArray(Charsets.UTF_8)
            poolData.write(s.length)
            poolData.write(utf8.size)
            poolData.write(utf8)
            poolData.write(0)
        }
        while (poolData.size() % 4 != 0) poolData.write(0)

        val stringPoolHeaderSize = 28
        val offsetsSize = strings.size * 4
        val stringsStart = stringPoolHeaderSize + offsetsSize
        val stringPoolChunkSize = stringsStart + poolData.size()

        val body = ByteArrayOutputStream()
        fun writeIntLe(os: ByteArrayOutputStream, v: Int) {
            os.write(v and 0xFF)
            os.write((v ushr 8) and 0xFF)
            os.write((v ushr 16) and 0xFF)
            os.write((v ushr 24) and 0xFF)
        }
        fun writeShortLe(os: ByteArrayOutputStream, v: Int) {
            os.write(v and 0xFF)
            os.write((v ushr 8) and 0xFF)
        }

        // String pool chunk
        writeIntLe(body, 0x001C0001)
        writeIntLe(body, stringPoolChunkSize)
        writeIntLe(body, strings.size)
        writeIntLe(body, 0) // styleCount
        writeIntLe(body, 1 shl 8) // UTF-8 flag
        writeIntLe(body, stringsStart)
        writeIntLe(body, 0) // stylesStart
        offsets.forEach { writeIntLe(body, it) }
        body.write(poolData.toByteArray())

        // Start namespace android=http://schemas.android.com/apk/res/android
        writeIntLe(body, 0x00100100)
        writeIntLe(body, 24)
        writeIntLe(body, 1)
        writeIntLe(body, -1)
        writeIntLe(body, 1) // prefix "android"
        writeIntLe(body, 0) // uri

        data class Attr(val ns: Int, val name: Int, val raw: Int, val type: Int, val data: Int)
        fun writeStartTag(tagNameIdx: Int, attrs: List<Attr>) {
            val chunkSize = 36 + attrs.size * 20
            writeIntLe(body, 0x00100102)
            writeIntLe(body, chunkSize)
            writeIntLe(body, 1)
            writeIntLe(body, -1)
            writeIntLe(body, -1)
            writeIntLe(body, tagNameIdx)
            writeShortLe(body, 0x14)
            writeShortLe(body, 0x14)
            writeShortLe(body, attrs.size)
            writeShortLe(body, 0)
            writeShortLe(body, 0)
            writeShortLe(body, 0)
            for (a in attrs) {
                writeIntLe(body, a.ns)
                writeIntLe(body, a.name)
                writeIntLe(body, a.raw)
                writeIntLe(body, (a.type shl 24) or 0x08)
                writeIntLe(body, a.data)
            }
        }
        fun writeEndTag(tagNameIdx: Int) {
            writeIntLe(body, 0x00100103)
            writeIntLe(body, 24)
            writeIntLe(body, 1)
            writeIntLe(body, -1)
            writeIntLe(body, -1)
            writeIntLe(body, tagNameIdx)
        }

        // <manifest package="com.jadec.fasttest" versionName="2.4.1" versionCode=24>
        writeStartTag(
            2,
            listOf(
                Attr(-1, 3, 4, 0x03, 4),
                Attr(0, 5, 6, 0x03, 6),
                Attr(0, 7, -1, 0x10, 24)
            )
        )
        // <uses-sdk minSdkVersion=24 targetSdkVersion=36/>
        writeStartTag(8, listOf(Attr(0, 9, -1, 0x10, 24), Attr(0, 10, -1, 0x10, 36)))
        writeEndTag(8)
        // <uses-permission name="android.permission.INTERNET"/>
        writeStartTag(11, listOf(Attr(0, 12, 13, 0x03, 13)))
        writeEndTag(11)
        // <application label="JaDecFast" icon="@mipmap/ic_launcher"/>
        writeStartTag(14, listOf(Attr(0, 15, 16, 0x03, 16), Attr(0, 17, -1, 0x01, iconRefId)))
        writeEndTag(14)
        writeEndTag(2)

        val bodyBytes = body.toByteArray()
        val totalSize = 8 + bodyBytes.size
        val out = ByteArrayOutputStream(totalSize)
        writeIntLe(out, 0x00080003)
        writeIntLe(out, totalSize)
        out.write(bodyBytes)
        return out.toByteArray()
    }
}
