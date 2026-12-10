#include <jni.h>
#include <mgba/core/blip_buf.h>
#include <mgba/core/core.h>
#include <mgba/core/log.h>
#include <mgba/internal/arm/arm.h>
#include <mgba/internal/gb/gb.h>
#include <mgba/internal/gba/gba.h>
#include <mgba-util/vfs.h>

enum { GBA_BIOS_BYTES = 16 * 1024, MAX_PIXELS = 240 * 160, AUDIO_FRAMES = 2048 };

struct Session {
    struct mCore* core;
    uint8_t* rom;
    uint8_t* bios;
    color_t pixels[MAX_PIXELS];
    jint argb[MAX_PIXELS];
    jshort pcm[2 * AUDIO_FRAMES];
    unsigned width;
    unsigned height;
};

static void logMessage(struct mLogger* logger, int category, enum mLogLevel level,
                       const char* format, va_list arguments) {
    if (level & (mLOG_FATAL | mLOG_ERROR | mLOG_WARN)) {
        fprintf(stderr, "mGBA %s: ", mLogCategoryName(category));
        vfprintf(stderr, format, arguments);
        fputc('\n', stderr);
    }
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    static struct mLogger logger = { .log = logMessage };
    mLogSetDefaultLogger(&logger);
    return JNI_VERSION_1_8;
}

static struct VFile* memoryFile(JNIEnv* env, jbyteArray bytes, uint8_t** storage) {
    jsize size = (*env)->GetArrayLength(env, bytes);
    *storage = malloc((size_t) size);
    if (!*storage) {
        return NULL;
    }
    (*env)->GetByteArrayRegion(env, bytes, 0, size, (jbyte*) *storage);
    if ((*env)->ExceptionCheck(env)) {
        return NULL;
    }
    return VFileFromMemory(*storage, (size_t) size);
}

static void destroySession(struct Session* session) {
    mCoreConfigDeinit(&session->core->config);
    session->core->deinit(session->core);
    free(session->bios);
    free(session->rom);
    free(session);
}

JNIEXPORT jlong JNICALL Java_org_example_touemu_core_MgbaConsole_openCore(
        JNIEnv* env, jclass type, jboolean gba, jbyteArray bytes) {
    struct Session* session = calloc(1, sizeof(*session));
    if (!session) {
        return 0;
    }
    session->core = mCoreCreate(gba ? mPLATFORM_GBA : mPLATFORM_GB);
    struct mCore* core = session->core;
    if (!core || !core->init(core)) {
        free(core);
        free(session);
        return 0;
    }
    mCoreInitConfig(core, NULL);
    core->opts.useBios = false; // The frontend supplies the selected BIOS in memory.
    core->opts.volume = 0x100; // Unity gain. The frontend applies user volume after PCM generation.
    if (!gba) {
        mCoreConfigSetDefaultIntValue(&core->config, "sgb.borders", 0);
        core->loadConfig(core, &core->config);
    }

    struct VFile* rom = memoryFile(env, bytes, &session->rom);
    if (!rom || !core->loadROM(core, rom)) {
        if (rom && gba) {
            rom->close(rom); // The GBA loader drops the file on error.
        }
        destroySession(session);
        return 0;
    }

    core->desiredVideoDimensions(core, &session->width, &session->height);
    if (session->width * session->height > MAX_PIXELS) {
        destroySession(session);
        return 0;
    }
    core->setVideoBuffer(core, session->pixels, session->width);
    core->setAudioBufferSize(core, AUDIO_FRAMES);
    return (jlong) (intptr_t) session;
}

JNIEXPORT jboolean JNICALL Java_org_example_touemu_core_MgbaConsole_loadBios(
        JNIEnv* env, jclass type, jlong handle, jbyteArray bytes) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mCore* core = session->core;
    struct VFile* bios = memoryFile(env, bytes, &session->bios);
    if (!bios) {
        free(session->bios);
        session->bios = NULL;
        if (!(*env)->ExceptionCheck(env)) {
            jclass error = (*env)->FindClass(env, "java/io/IOException");
            if (error) {
                (*env)->ThrowNew(env, error, "Sem memória para carregar a BIOS.");
            }
        }
        return JNI_FALSE;
    }
    // The GB core checks the BIOS at reset. Check it here to report rejection immediately.
    if ((core->platform(core) == mPLATFORM_GB && !GBIsBIOS(bios)) || !core->loadBIOS(core, bios, 0)) {
        bios->close(bios);
        free(session->bios);
        session->bios = NULL;
        return JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_org_example_touemu_core_MgbaConsole_resetCore(
        JNIEnv* env, jclass type, jlong handle) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mCore* core = session->core;
    core->opts.skipBios = !session->bios && core->platform(core) == mPLATFORM_GBA;
    core->setKeys(core, 0);
    core->reset(core);
    if (session->bios && core->platform(core) == mPLATFORM_GBA) {
        struct ARMCore* cpu = core->cpu;
        // mGBA can skip the BIOS for a cartridge with a modified logo. Honor the requested boot.
        if ((uint32_t) cpu->gprs[ARM_PC] >= GBA_BIOS_BYTES) {
            ARMReset(cpu);
            mTimingInterrupt(core->timing);
        }
    }
    memset(session->pixels, 0, sizeof(session->pixels));
}

JNIEXPORT jdouble JNICALL Java_org_example_touemu_core_MgbaConsole_coreFrameRate(
        JNIEnv* env, jclass type, jlong handle) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mCore* core = session->core;
    return (double) core->frequency(core) / core->frameCycles(core);
}

JNIEXPORT void JNICALL Java_org_example_touemu_core_MgbaConsole_runCoreFrame(
        JNIEnv* env, jclass type, jlong handle, jint keys, jintArray pixels) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mCore* core = session->core;
    core->setKeys(core, (uint32_t) keys);
    core->runFrame(core);

    unsigned pixelCount = session->width * session->height;
    for (unsigned i = 0; i < pixelCount; i++) {
        session->argb[i] = (jint) (0xFF000000u | M_RGB8_TO_NATIVE(session->pixels[i]));
    }
    (*env)->SetIntArrayRegion(env, pixels, 0, (jsize) pixelCount, session->argb);
}

JNIEXPORT void JNICALL Java_org_example_touemu_core_MgbaConsole_configureSampleRate(
        JNIEnv* env, jclass type, jlong handle, jint sampleRate) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mCore* core = session->core;
    for (int channel = 0; channel < 2; ++channel) {
        blip_t* buffer = core->getAudioChannel(core, channel);
        // Drop queued samples at the previous rate without resetting the waveform integrator.
        int available = blip_samples_avail(buffer);
        while (available > 0) {
            int count = available < AUDIO_FRAMES ? available : AUDIO_FRAMES;
            available -= blip_read_samples(buffer, session->pcm, count, 0);
        }
        blip_set_rates(buffer, core->frequency(core), sampleRate);
    }
}

JNIEXPORT void JNICALL Java_org_example_touemu_core_MgbaConsole_enableTrack(
        JNIEnv* env, jclass type, jlong handle, jint id, jboolean enabled) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    session->core->enableAudioChannel(session->core, (size_t) id, enabled == JNI_TRUE);
}

JNIEXPORT jint JNICALL Java_org_example_touemu_core_MgbaConsole_drainCoreSamples(
        JNIEnv* env, jclass type, jlong handle, jshortArray destination) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mCore* core = session->core;
    blip_t* left = core->getAudioChannel(core, 0);
    blip_t* right = core->getAudioChannel(core, 1);
    int count = (*env)->GetArrayLength(env, destination) / 2;
    count = count < AUDIO_FRAMES ? count : AUDIO_FRAMES;
    int available = blip_samples_avail(left);
    count = count < available ? count : available;
    available = blip_samples_avail(right);
    count = count < available ? count : available;
    if (count > 0) {
        blip_read_samples(left, session->pcm, count, 1);
        blip_read_samples(right, session->pcm + 1, count, 1);
        (*env)->SetShortArrayRegion(env, destination, 0, 2 * count, session->pcm);
    }
    return 2 * count;
}

JNIEXPORT void JNICALL Java_org_example_touemu_core_MgbaConsole_closeCore(
        JNIEnv* env, jclass type, jlong handle) {
    destroySession((struct Session*) (intptr_t) handle);
}
