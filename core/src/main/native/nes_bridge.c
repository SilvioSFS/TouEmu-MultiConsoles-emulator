#include <jni.h>
#include <emulator.h>

enum { AUDIO_FRAMES = 4096 };

struct NesSession {
    Emulator* core;
    u8* rom;
    unsigned keys[2];
    RGBAFrameBuffer rgba;
    jint argb[SCREEN_WIDTH * SCREEN_HEIGHT];
    jshort pcm[AUDIO_FRAMES];
    unsigned pcmLength;
    unsigned pcmOffset;
    float dcLevel;
};

JNIEXPORT void JNICALL Java_org_example_touemu_nes_NesConsole_configureCheats(
        JNIEnv* env, jclass type, jlong handle, jintArray data) {
    struct NesSession* session = (struct NesSession*)(intptr_t) handle;
    Emulator* core = session->core;
    jint patches[64 * 3];
    jsize size = (*env)->GetArrayLength(env, data);
    if (size > 64 * 3 || size % 3 != 0) {
        return;
    }
    (*env)->GetIntArrayRegion(env, data, 0, size, patches);
    if ((*env)->ExceptionCheck(env)) {
        return;
    }
    for (jsize i = 0; i < size / 3; ++i) {
        core->game_genie[i].address = (u16) patches[3 * i];
        core->game_genie[i].value = (u8) patches[3 * i + 1];
        core->game_genie[i].compare = patches[3 * i + 2];
    }
    core->game_genie_count = size / 3;
}

static void readJoypad(SystemInput* input, void* user, bool strobe) {
    struct NesSession* session = user;
    (void) strobe;
    for (unsigned port = 0; port < 2; ++port) {
        unsigned keys = session->keys[port];
        input->port[port].type = CONTROLLER_JOYPAD;
        input->port[port].joyp = (JoypadInput) {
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
}

static void destroySession(struct NesSession* session) {
    emulator_delete(session->core);
    free(session->rom);
    free(session);
}

static void copyVideo(JNIEnv* env, struct NesSession* session, jintArray pixels) {
    emulator_convert_frame_buffer(session->core, session->rgba);
    for (unsigned i = 0; i < SCREEN_WIDTH * SCREEN_HEIGHT; ++i) {
        RGBA rgba = session->rgba[i];
        session->argb[i] = (jint)(0xFF000000u | ((rgba & 0xFFu) << 16)
                | (rgba & 0xFF00u) | ((rgba >> 16) & 0xFFu));
    }
    (*env)->SetIntArrayRegion(env, pixels, 0, SCREEN_WIDTH * SCREEN_HEIGHT, session->argb);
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
        JNIEnv* env, jclass type, jlong handle, jint keys, jint secondKeys, jintArray pixels) {
    struct NesSession* session = (struct NesSession*)(intptr_t) handle;
    Emulator* core = session->core;
    AudioBuffer* audio = emulator_get_audio_buffer(core);
    session->keys[0] = (unsigned) keys;
    session->keys[1] = (unsigned) secondKeys;
    audio->position = audio->data;

    // Frame events delimit real PPU frames, including the NTSC short frame.
    Ticks deadline = emulator_get_ticks(core) + 2 * core->master_ticks_per_frame;
    unsigned event;
    do {
        event = emulator_run_until(core, deadline);
    } while (!(event & (EMULATOR_EVENT_NEW_FRAME | EMULATOR_EVENT_UNTIL_TICKS)));

    copyVideo(env, session, pixels);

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

JNIEXPORT jbyteArray JNICALL Java_org_example_touemu_nes_NesConsole_captureCoreState(
        JNIEnv* env, jclass type, jlong handle) {
    struct NesSession* session = (struct NesSession*)(intptr_t) handle;
    FileData state;
    emulator_init_state_file_data(&state);
    jbyteArray snapshot = NULL;
    if (state.data && SUCCESS(emulator_write_state(session->core, &state))) {
        snapshot = (*env)->NewByteArray(env, (jsize) (state.size + sizeof(FrameBuffer)));
        if (snapshot) {
            (*env)->SetByteArrayRegion(env, snapshot, 0, (jsize) state.size, (const jbyte*) state.data);
            (*env)->SetByteArrayRegion(env, snapshot, (jsize) state.size, sizeof(FrameBuffer),
                    (const jbyte*) session->core->frame_buffer);
        }
    }
    file_data_delete(&state);
    return snapshot;
}

JNIEXPORT jboolean JNICALL Java_org_example_touemu_nes_NesConsole_restoreCoreState(
        JNIEnv* env, jclass type, jlong handle, jbyteArray snapshot, jintArray pixels) {
    struct NesSession* session = (struct NesSession*)(intptr_t) handle;
    Emulator* core = session->core;
    if ((*env)->GetArrayLength(env, snapshot) != sizeof(S) + sizeof(FrameBuffer)) {
        return JNI_FALSE;
    }
    FileData state;
    emulator_init_state_file_data(&state);
    if (!state.data) {
        return JNI_FALSE;
    }
    (*env)->GetByteArrayRegion(env, snapshot, 0, (jsize) state.size, (jbyte*) state.data);
    bool restored = !(*env)->ExceptionCheck(env) && SUCCESS(emulator_read_state(core, &state));
    file_data_delete(&state);
    if (!restored) {
        return JNI_FALSE;
    }
    (*env)->GetByteArrayRegion(env, snapshot, sizeof(S), sizeof(FrameBuffer), (jbyte*) core->frame_buffer);
    copyVideo(env, session, pixels);

    AudioBuffer* audio = emulator_get_audio_buffer(core);
    memset(audio->buffer, 0, sizeof(audio->buffer));
    audio->bufferi = 0;
    audio->freq_counter = 0;
    audio->position = audio->data;
    core->s.a.update |= 0x1F; // Recompute the mix with the currently selected channels.
    session->dcLevel = 0;
    session->pcmLength = 0;
    session->pcmOffset = 0;
    return JNI_TRUE;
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

JNIEXPORT jint JNICALL Java_org_example_touemu_nes_NesConsole_peekCoreByte(
        JNIEnv* env, jclass type, jlong handle, jint address) {
    (void) env;
    (void) type;
    struct NesSession* session = (struct NesSession*)(intptr_t) handle;
    Emulator* core = session->core;
    u16 addr = (u16) (address & 0xFFFF);
    if (addr < 0x2000) {
        return (jint) core->s.c.ram[addr & 0x7FF];
    }
    if (addr >= 0x6000 && addr < 0x8000) {
        return (jint) core->s.c.prg_ram[addr & 0x1FFF];
    }
    return 0;
}

JNIEXPORT void JNICALL Java_org_example_touemu_nes_NesConsole_closeCore(
        JNIEnv* env, jclass type, jlong handle) {
    destroySession((struct NesSession*)(intptr_t) handle);
}
