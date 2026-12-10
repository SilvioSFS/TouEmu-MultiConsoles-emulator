#include <jni.h>
#include <emulator.h>

enum { AUDIO_FRAMES = 4096 };

struct NesSession {
    Emulator* core;
    u8* rom;
    unsigned keys;
    RGBAFrameBuffer rgba;
    jint argb[SCREEN_WIDTH * SCREEN_HEIGHT];
    jshort pcm[AUDIO_FRAMES];
    unsigned pcmLength;
    unsigned pcmOffset;
    float dcLevel;
};

static void readJoypad(SystemInput* input, void* user, bool strobe) {
    struct NesSession* session = user;
    unsigned keys = session->keys;
    (void) strobe;
    input->port[0].type = CONTROLLER_JOYPAD;
    input->port[0].joyp = (JoypadInput) {
        .A = (keys & 1) != 0,
        .B = (keys & 2) != 0,
        .select = (keys & 4) != 0,
        .start = (keys & 8) != 0,
        .up = (keys & 16) != 0,
        .down = (keys & 32) != 0,
        .left = (keys & 64) != 0,
        .right = (keys & 128) != 0,
    };
}

static void destroySession(struct NesSession* session) {
    emulator_delete(session->core);
    free(session->rom);
    free(session);
}

JNIEXPORT jlong JNICALL Java_org_example_touemu_nes_NesConsole_openCore(
        JNIEnv* env, jclass type, jbyteArray rom, jint sampleRate) {
    jsize size = (*env)->GetArrayLength(env, rom);
    struct NesSession* session = calloc(1, sizeof(*session));
    if (!session) {
        return 0;
    }
    session->rom = malloc((size_t) size);
    if (!session->rom) {
        destroySession(session);
        return 0;
    }
    (*env)->GetByteArrayRegion(env, rom, 0, size, (jbyte*) session->rom);
    if ((*env)->ExceptionCheck(env)) {
        destroySession(session);
        return 0;
    }
    EmulatorInit init = {
        .rom = {session->rom, (size_t) size},
        .audio_frequency = sampleRate,
        .audio_frames = AUDIO_FRAMES,
        .ram_init = RAM_INIT_ZERO,
    };
    session->core = emulator_new(&init);
    if (!session->core) {
        destroySession(session);
        return 0;
    }
    emulator_set_joypad_callback(session->core, readJoypad, session);
    return (jlong)(intptr_t) session;
}

JNIEXPORT jdouble JNICALL Java_org_example_touemu_nes_NesConsole_coreFrameRate(
        JNIEnv* env, jclass type, jlong handle) {
    struct NesSession* session = (struct NesSession*)(intptr_t) handle;
    return (double) session->core->master_ticks_per_second / session->core->master_ticks_per_frame;
}

JNIEXPORT void JNICALL Java_org_example_touemu_nes_NesConsole_runCoreFrame(
        JNIEnv* env, jclass type, jlong handle, jint keys, jintArray pixels) {
    struct NesSession* session = (struct NesSession*)(intptr_t) handle;
    Emulator* core = session->core;
    AudioBuffer* audio = emulator_get_audio_buffer(core);
    session->keys = (unsigned) keys;
    audio->position = audio->data;

    // Frame events delimit real PPU frames, including the NTSC short frame.
    Ticks deadline = emulator_get_ticks(core) + 2 * core->master_ticks_per_frame;
    unsigned event;
    do {
        event = emulator_run_until(core, deadline);
    } while (!(event & (EMULATOR_EVENT_NEW_FRAME | EMULATOR_EVENT_UNTIL_TICKS)));

    emulator_convert_frame_buffer(core, session->rgba);
    for (unsigned i = 0; i < SCREEN_WIDTH * SCREEN_HEIGHT; ++i) {
        RGBA rgba = session->rgba[i];
        session->argb[i] = (jint)(0xFF000000u | ((rgba & 0xFFu) << 16)
                | (rgba & 0xFF00u) | ((rgba >> 16) & 0xFFu));
    }
    (*env)->SetIntArrayRegion(env, pixels, 0, SCREEN_WIDTH * SCREEN_HEIGHT, session->argb);

    session->pcmOffset = 0;
    unsigned frames = audio_buffer_get_frames(audio);
    session->pcmLength = frames < AUDIO_FRAMES ? frames : AUDIO_FRAMES;
    // The native mixer is unipolar. Remove its DC component before producing PCM16.
    float dcCoefficient = 125.0f / audio->frequency;
    for (unsigned i = 0; i < session->pcmLength; ++i) {
        float raw = audio->data[i];
        session->dcLevel += dcCoefficient * (raw - session->dcLevel);
        float centered = (raw - session->dcLevel) * 32768.0f;
        session->pcm[i] = (jshort) CLAMP(centered, -32768.0f, 32767.0f);
    }
}

JNIEXPORT void JNICALL Java_org_example_touemu_nes_NesConsole_resetCore(
        JNIEnv* env, jclass type, jlong handle) {
    struct NesSession* session = (struct NesSession*)(intptr_t) handle;
    emulator_set_reset(session->core, true);
    emulator_set_reset(session->core, false);
    session->pcmLength = 0;
    session->pcmOffset = 0;
}

JNIEXPORT void JNICALL Java_org_example_touemu_nes_NesConsole_configureSampleRate(
        JNIEnv* env, jclass type, jlong handle, jint sampleRate) {
    struct NesSession* session = (struct NesSession*)(intptr_t) handle;
    emulator_get_audio_buffer(session->core)->frequency = sampleRate;
    session->pcmLength = 0;
    session->pcmOffset = 0;
}

JNIEXPORT void JNICALL Java_org_example_touemu_nes_NesConsole_enableTrack(
        JNIEnv* env, jclass type, jlong handle, jint id, jboolean enabled) {
    struct NesSession* session = (struct NesSession*)(intptr_t) handle;
    Emulator* core = session->core;
    u8 bit = 1u << id;
    if (enabled) {
        core->config.muted_channels &= ~bit;
    } else {
        core->config.muted_channels |= bit;
    }
    core->s.a.update |= bit;
}

JNIEXPORT jint JNICALL Java_org_example_touemu_nes_NesConsole_drainCoreSamples(
        JNIEnv* env, jclass type, jlong handle, jshortArray destination) {
    struct NesSession* session = (struct NesSession*)(intptr_t) handle;
    unsigned capacity = (unsigned) (*env)->GetArrayLength(env, destination);
    unsigned count = session->pcmLength - session->pcmOffset;
    count = count < capacity ? count : capacity;
    if (count > 0) {
        (*env)->SetShortArrayRegion(env, destination, 0, (jsize) count, session->pcm + session->pcmOffset);
        session->pcmOffset += count;
    }
    return (jint) count;
}

JNIEXPORT void JNICALL Java_org_example_touemu_nes_NesConsole_closeCore(
        JNIEnv* env, jclass type, jlong handle) {
    destroySession((struct NesSession*)(intptr_t) handle);
}
