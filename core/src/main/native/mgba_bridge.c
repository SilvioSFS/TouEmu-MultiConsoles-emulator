#include <jni.h>
#include <mgba/core/blip_buf.h>
#include <mgba/core/cheats.h>
#include <mgba/core/core.h>
#include <mgba/core/log.h>
#include <mgba/core/serialize.h>
#include <mgba/internal/arm/arm.h>
#include <mgba/internal/gb/gb.h>
#include <mgba/internal/gb/serialize.h>
#include <mgba/internal/gba/gba.h>
#include <mgba/internal/gba/serialize.h>
#include <mgba-util/vfs.h>

#include "mgba_link.h"

enum { GBA_BIOS_BYTES = 16 * 1024, MAX_PIXELS = 240 * 160, AUDIO_FRAMES = 2048 };

struct SessionRumble {
    struct mRumble peripheral;
    bool active;
};

struct Session {
    struct mCore* core;
    struct SessionRumble rumble;
    uint8_t* rom;
    uint8_t* bios;
    color_t pixels[MAX_PIXELS];
    jint argb[MAX_PIXELS];
    jshort pcm[2 * AUDIO_FRAMES];
    unsigned width;
    unsigned height;
};

static void setRumble(struct mRumble* peripheral, int enable) {
    struct SessionRumble* rumble = (struct SessionRumble*) peripheral;
    rumble->active = enable != 0;
}

static void copyVideo(JNIEnv* env, struct Session* session, jintArray pixels) {
    unsigned pixelCount = session->width * session->height;
    for (unsigned i = 0; i < pixelCount; i++) {
        session->argb[i] = (jint) (0xFF000000u | M_RGB8_TO_NATIVE(session->pixels[i]));
    }
    (*env)->SetIntArrayRegion(env, pixels, 0, (jsize) pixelCount, session->argb);
}

static uint8_t* cartridgeRam(struct mCore* core, size_t* size) {
    // No battery file is loaded by this frontend. Keep the whole in-memory area, including GB MBC6 flash.
    if (core->platform(core) == mPLATFORM_GBA) {
        struct GBA* gba = core->board;
        struct GBASavedata* data = &gba->memory.savedata;
        *size = data->data ? GBASavedataSize(data) : 0;
        return data->data;
    }
    struct GB* gb = core->board;
    *size = gb->memory.sram ? gb->sramSize : 0;
    return gb->memory.sram;
}

static void clearRewoundAudio(struct mCore* core) {
    if (core->platform(core) == mPLATFORM_GBA) {
        struct GBA* gba = core->board;
        gba->audio.clock = 0;
        gba->audio.lastLeft = 0;
        gba->audio.lastRight = 0;
    } else {
        struct GB* gb = core->board;
        gb->audio.clock = 0;
        gb->audio.lastLeft = 0;
        gb->audio.lastRight = 0;
    }
    blip_clear(core->getAudioChannel(core, 0));
    blip_clear(core->getAudioChannel(core, 1));
}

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
    return JNI_VERSION_1_6;
}

JNIEXPORT jint JNICALL Java_org_example_touemu_core_MgbaConsole_configureCheats(
        JNIEnv* env, jclass type, jlong handle, jobjectArray codes) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mCheatDevice* device = session->core->cheatDevice(session->core);
    jsize count = (*env)->GetArrayLength(env, codes);
    struct mCheatSet* replacement = NULL;
    if (count > 0) {
        replacement = device->createSet(device, "TouEmu");
        for (jsize i = 0; i < count; ++i) {
            jstring code = (*env)->GetObjectArrayElement(env, codes, i);
            const char* line = (*env)->GetStringUTFChars(env, code, NULL);
            bool accepted = line && mCheatAddLine(replacement, line, 0);
            if (line) {
                (*env)->ReleaseStringUTFChars(env, code, line);
            }
            (*env)->DeleteLocalRef(env, code);
            if (!accepted) {
                mCheatSetDeinit(replacement);
                return i + 1;
            }
        }
    }
    while (mCheatSetsSize(&device->cheats)) {
        struct mCheatSet* previous = *mCheatSetsGetPointer(&device->cheats, 0);
        previous->enabled = false;
        mCheatRefresh(device, previous);
        mCheatRemoveSet(device, previous);
        mCheatSetDeinit(previous);
    }
    if (replacement) {
        mCheatAddSet(device, replacement);
        mCheatRefresh(device, replacement);
    }
    return 0;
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
    session->rumble.peripheral.setRumble = setRumble;
    core->setPeripheral(core, mPERIPH_RUMBLE, &session->rumble.peripheral);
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
    session->rumble.active = false;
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
    copyVideo(env, session, pixels);
}

JNIEXPORT jlong JNICALL Java_org_example_touemu_core_MgbaConsole_openLink(
        JNIEnv* env, jclass type, jlong firstHandle, jlong secondHandle) {
    struct Session* first = (struct Session*) (intptr_t) firstHandle;
    struct Session* second = (struct Session*) (intptr_t) secondHandle;
    return (jlong) (intptr_t) touEmuLinkOpen(first->core, second->core);
}

JNIEXPORT jboolean JNICALL Java_org_example_touemu_core_MgbaConsole_runLinkedFrame(
        JNIEnv* env, jclass type, jlong link, jlong firstHandle, jlong secondHandle,
        jint firstKeys, jint secondKeys, jintArray firstPixels, jintArray secondPixels) {
    if (!touEmuLinkRunFrame((struct TouEmuLink*) (intptr_t) link, firstKeys, secondKeys)) {
        return JNI_FALSE;
    }
    copyVideo(env, (struct Session*) (intptr_t) firstHandle, firstPixels);
    copyVideo(env, (struct Session*) (intptr_t) secondHandle, secondPixels);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_org_example_touemu_core_MgbaConsole_closeLink(
        JNIEnv* env, jclass type, jlong link) {
    touEmuLinkClose((struct TouEmuLink*) (intptr_t) link);
}

JNIEXPORT void JNICALL Java_org_example_touemu_core_MgbaConsole_fixCoreClock(
        JNIEnv* env, jclass type, jlong handle) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    session->core->rtc.override = RTC_FIXED;
    session->core->rtc.value = INT64_C(946728000000); // 2000-01-01T12:00Z.
}

JNIEXPORT jlong JNICALL Java_org_example_touemu_core_MgbaConsole_coreCalendar(
        JNIEnv* env, jclass type, jlong handle) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mRTCSource* rtc = &session->core->rtc.d;
    time_t value = rtc->unixTime(rtc);
    struct tm calendar = {0};
    localtime_r(&value, &calendar); // The GBA GPIO presents the host's local calendar.
    uint64_t key = (unsigned) calendar.tm_year;
    key = (key << 8) | (unsigned) calendar.tm_mon;
    key = (key << 8) | (unsigned) calendar.tm_mday;
    key = (key << 8) | (unsigned) calendar.tm_wday;
    key = (key << 8) | (unsigned) calendar.tm_hour;
    key = (key << 8) | (unsigned) calendar.tm_min;
    return (jlong) ((key << 8) | (unsigned) calendar.tm_sec);
}

static uint64_t hashSession(uint64_t hash, struct Session* session, void* state) {
    struct mCore* core = session->core;
    size_t size = core->stateSize(core);
    memset(state, 0, size);
    if (core->platform(core) == mPLATFORM_GBA) {
        GBASerialize(core->board, state);
    } else {
        // The normal GB save-state API runs the CPU until an instruction boundary.
        GBSerialize(core->board, state);
    }
    hash = touEmuChecksumBytes(hash, state, size);
    size_t saveBytes;
    uint8_t* save = cartridgeRam(core, &saveBytes);
    hash = touEmuChecksumBytes(hash, save, saveBytes);
    return touEmuChecksumBytes(hash, session->pixels, session->width * session->height * sizeof(color_t));
}

JNIEXPORT jlong JNICALL Java_org_example_touemu_core_MgbaConsole_linkedFingerprint(
        JNIEnv* env, jclass type, jlong link, jlong firstHandle, jlong secondHandle) {
    struct Session* first = (struct Session*) (intptr_t) firstHandle;
    struct Session* second = (struct Session*) (intptr_t) secondHandle;
    void* state = malloc(first->core->stateSize(first->core));
    if (!state) {
        jclass error = (*env)->FindClass(env, "java/lang/IllegalStateException");
        if (error) {
            (*env)->ThrowNew(env, error, "Sem memória para conferir a sincronia do cabo link.");
        }
        return 0;
    }
    uint64_t hash = touEmuLinkChecksum((struct TouEmuLink*) (intptr_t) link, UINT64_C(14695981039346656037));
    hash = hashSession(hashSession(hash, first, state), second, state);
    free(state);
    return (jlong) hash;
}

JNIEXPORT jbyteArray JNICALL Java_org_example_touemu_core_MgbaConsole_captureCoreState(
        JNIEnv* env, jclass type, jlong handle) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mCore* core = session->core;
    struct VFile* state = VFileMemChunk(NULL, 0);
    if (!state) {
        return NULL;
    }
    jbyteArray snapshot = NULL;
    if (mCoreSaveStateNamed(core, state, SAVESTATE_RTC)) {
        size_t videoBytes = session->width * session->height * sizeof(color_t);
        size_t saveBytes;
        const uint8_t* save = cartridgeRam(core, &saveBytes);
        uint32_t saveLength = (uint32_t) saveBytes;
        size_t stateBytes = state->size(state);
        size_t stateOffset = sizeof(saveLength) + videoBytes + saveBytes;
        const void* serialized = state->map(state, stateBytes, MAP_READ);
        if (serialized && stateOffset + stateBytes <= INT32_MAX) {
            // Header, native framebuffer, cartridge RAM, then the mGBA state.
            snapshot = (*env)->NewByteArray(env, (jsize) (stateOffset + stateBytes));
            if (snapshot) {
                (*env)->SetByteArrayRegion(env, snapshot, 0, sizeof(saveLength), (const jbyte*) &saveLength);
                (*env)->SetByteArrayRegion(env, snapshot, sizeof(saveLength), (jsize) videoBytes,
                        (const jbyte*) session->pixels);
                if (saveBytes) {
                    (*env)->SetByteArrayRegion(env, snapshot, (jsize) (sizeof(saveLength) + videoBytes),
                            (jsize) saveBytes, (const jbyte*) save);
                }
                (*env)->SetByteArrayRegion(env, snapshot, (jsize) stateOffset, (jsize) stateBytes, serialized);
            }
        }
        if (serialized) {
            state->unmap(state, (void*) serialized, stateBytes);
        }
    }
    state->close(state);
    return snapshot;
}

JNIEXPORT jboolean JNICALL Java_org_example_touemu_core_MgbaConsole_restoreCoreState(
        JNIEnv* env, jclass type, jlong handle, jbyteArray snapshot, jintArray pixels) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mCore* core = session->core;
    uint32_t saveLength;
    size_t videoBytes = session->width * session->height * sizeof(color_t);
    size_t saveOffset = sizeof(saveLength) + videoBytes;
    size_t size = (*env)->GetArrayLength(env, snapshot);
    if (size < saveOffset + core->stateSize(core)) {
        return JNI_FALSE;
    }
    jbyte* data = (*env)->GetByteArrayElements(env, snapshot, NULL);
    if (!data) {
        return JNI_FALSE;
    }
    memcpy(&saveLength, data, sizeof(saveLength));
    bool restored = false;
    if (saveLength <= size - saveOffset - core->stateSize(core)) {
        size_t stateOffset = saveOffset + saveLength;
        struct VFile* state = VFileFromConstMemory(data + stateOffset, size - stateOffset);
        if (state) {
            restored = mCoreLoadStateNamed(core, state, SAVESTATE_RTC);
            state->close(state);
        }
    }
    if (restored) {
        size_t saveBytes;
        uint8_t* save = cartridgeRam(core, &saveBytes);
        restored = saveLength == saveBytes;
        if (restored) {
            if (saveBytes) {
                memcpy(save, data + saveOffset, saveBytes);
            }
            memcpy(session->pixels, data + sizeof(saveLength), videoBytes);
            session->rumble.active = false;
            clearRewoundAudio(core);
            copyVideo(env, session, pixels);
        }
    }
    (*env)->ReleaseByteArrayElements(env, snapshot, data, JNI_ABORT);
    return restored ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_org_example_touemu_core_MgbaConsole_coreRumbleActive(
        JNIEnv* env, jclass type, jlong handle) {
    struct Session* session = (struct Session*) (intptr_t) handle;
    return session->rumble.active ? JNI_TRUE : JNI_FALSE;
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

JNIEXPORT jint JNICALL Java_org_example_touemu_core_MgbaConsole_readCoreMemory8(
        JNIEnv* env, jclass type, jlong handle, jint address) {
    (void) env;
    (void) type;
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mCore* core = session->core;
    return (jint) (core->rawRead8(core, (uint32_t) address, -1) & 0xFFu);
}

JNIEXPORT jlong JNICALL Java_org_example_touemu_core_MgbaConsole_readCoreRegister(
        JNIEnv* env, jclass type, jlong handle, jstring name) {
    (void) type;
    struct Session* session = (struct Session*) (intptr_t) handle;
    struct mCore* core = session->core;
    if (!name || !core->readRegister) {
        return -1;
    }
    const char* regName = (*env)->GetStringUTFChars(env, name, NULL);
    if (!regName) {
        return -1;
    }
    uint32_t value = 0;
    bool ok = core->readRegister(core, regName, &value);
    (*env)->ReleaseStringUTFChars(env, name, regName);
    return ok ? (jlong) (uint64_t) value : -1;
}

JNIEXPORT void JNICALL Java_org_example_touemu_core_MgbaConsole_closeCore(
        JNIEnv* env, jclass type, jlong handle) {
    destroySession((struct Session*) (intptr_t) handle);
}
