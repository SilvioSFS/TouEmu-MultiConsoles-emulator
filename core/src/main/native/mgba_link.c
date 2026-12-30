/* SPDX-License-Identifier: MIT */
#include "mgba_link.h"

#include <mgba/internal/gb/gb.h>
#include <mgba/internal/gb/sio/lockstep.h>
#include <mgba/internal/gba/gba.h>
#include <mgba/internal/gba/sio/lockstep.h>

struct TouEmuLink {
    struct mCore* ports[2];
    bool gba;
    union {
        struct GBASIOLockstep gba;
        struct GBSIOLockstep gb;
    } bus;
    union {
        struct GBASIOLockstepNode gba[2];
        struct GBSIOLockstepNode gb[2];
    } nodes;
    int32_t cyclesPosted[2];
    bool asleep[2];
    unsigned waitingMask;
};

static struct mLockstep* lockstep(struct TouEmuLink* link) {
    return link->gba ? &link->bus.gba.d : &link->bus.gb.d;
}

static int portForId(struct TouEmuLink* link, int id) {
    // A Game Boy can take over the clock role when it starts a transfer.
    int firstId = link->gba ? link->nodes.gba[0].id : link->nodes.gb[0].id;
    return firstId == id ? 0 : 1;
}

static bool signalPeer(struct mLockstep* bus, unsigned mask) {
    struct TouEmuLink* link = bus->context;
    int master = portForId(link, 0);
    link->waitingMask &= ~mask;
    if (!link->waitingMask && link->asleep[master]) {
        link->asleep[master] = false;
        return true;
    }
    return false;
}

static bool waitForPeer(struct mLockstep* bus, unsigned mask) {
    struct TouEmuLink* link = bus->context;
    int master = portForId(link, 0);
    bool wasAwake = !link->asleep[master];
    link->waitingMask |= mask;
    link->asleep[master] = true;
    return wasAwake;
}

static void postToSlave(struct TouEmuLink* link, int32_t cycles) {
    int port = portForId(link, 1);
    link->cyclesPosted[port] += cycles;
    if (link->asleep[port]) {
        if (link->gba) {
            link->nodes.gba[port].nextEvent += link->cyclesPosted[port];
        } else {
            link->nodes.gb[port].nextEvent += link->cyclesPosted[port];
        }
        link->asleep[port] = false;
    }
}

static void addCycles(struct mLockstep* bus, int id, int32_t cycles) {
    struct TouEmuLink* link = bus->context;
    int slave = portForId(link, 1);
    if (id) {
        link->cyclesPosted[slave] += cycles;
        // The GB idle event gives itself a quantum only to keep running without a transfer.
        if (!link->gba && bus->transferActive == TRANSFER_IDLE && link->cyclesPosted[slave] > cycles) {
            link->cyclesPosted[slave] = cycles;
        }
    } else if (!link->gba || ((struct GBA*) link->ports[slave]->board)->sio.mode <= SIO_MULTI) {
        postToSlave(link, cycles);
    }
}

static int32_t useCycles(struct mLockstep* bus, int id, int32_t cycles) {
    struct TouEmuLink* link = bus->context;
    int port = portForId(link, id);
    link->cyclesPosted[port] -= cycles;
    if (link->cyclesPosted[port] <= 0) {
        link->asleep[port] = true;
    }
    return link->cyclesPosted[port];
}

static int32_t unusedCycles(struct mLockstep* bus, int id) {
    struct TouEmuLink* link = bus->context;
    return link->cyclesPosted[portForId(link, id)];
}

static void unload(struct mLockstep* bus, int id) {
    struct TouEmuLink* link = bus->context;
    if (id) {
        int port = portForId(link, id);
        link->cyclesPosted[port] = 0;
        link->asleep[port] = false;
        signalPeer(bus, 1u << id);
    } else {
        int master = portForId(link, 0);
        postToSlave(link, link->gba ? link->nodes.gba[master].eventDiff : link->nodes.gb[master].eventDiff);
    }
}

struct TouEmuLink* touEmuLinkOpen(struct mCore* first, struct mCore* second) {
    enum mPlatform platform = first->platform(first);
    if (first == second || second->platform(second) != platform) {
        return NULL;
    }
    struct TouEmuLink* link = calloc(1, sizeof(*link));
    if (!link) {
        return NULL;
    }
    link->gba = platform == mPLATFORM_GBA;
    link->ports[0] = first;
    link->ports[1] = second;
    struct mLockstep* bus = lockstep(link);
    mLockstepInit(bus);
    bus->context = link;
    bus->signal = signalPeer;
    bus->wait = waitForPeer;
    bus->addCycles = addCycles;
    bus->useCycles = useCycles;
    bus->unusedCycles = unusedCycles;
    bus->unload = unload;
    if (link->gba) {
        GBASIOLockstepInit(&link->bus.gba);
        for (int i = 0; i < 2; ++i) {
            GBASIOLockstepNodeCreate(&link->nodes.gba[i]);
            GBASIOLockstepAttachNode(&link->bus.gba, &link->nodes.gba[i]);
        }
        for (int i = 0; i < 2; ++i) {
            struct GBA* gba = link->ports[i]->board;
            GBASIOSetDriver(&gba->sio, &link->nodes.gba[i].d, SIO_MULTI);
            GBASIOSetDriver(&gba->sio, &link->nodes.gba[i].d, SIO_NORMAL_32);
        }
    } else {
        GBSIOLockstepInit(&link->bus.gb);
        for (int i = 0; i < 2; ++i) {
            GBSIOLockstepNodeCreate(&link->nodes.gb[i]);
            GBSIOLockstepAttachNode(&link->bus.gb, &link->nodes.gb[i]);
        }
        for (int i = 0; i < 2; ++i) {
            struct GB* gb = link->ports[i]->board;
            GBSIOSetDriver(&gb->sio, &link->nodes.gb[i].d);
        }
    }
    return link;
}

bool touEmuLinkRunFrame(struct TouEmuLink* link, uint32_t firstKeys, uint32_t secondKeys) {
    struct mCore* first = link->ports[0];
    struct mCore* second = link->ports[1];
    first->setKeys(first, firstKeys);
    second->setKeys(second, secondKeys);
    uint32_t initial[] = {first->frameCounter(first), second->frameCounter(second)};
    uint32_t startedAt[] = {mTimingCurrentTime(first->timing), mTimingCurrentTime(second->timing)};
    // GB timing events use the double-speed clock even when the cartridge runs at normal speed.
    unsigned cycleLimit = link->gba ? 2 : 4;
    uint32_t firstLimit = first->frameCycles(first) * cycleLimit;
    uint32_t secondLimit = second->frameCycles(second) * cycleLimit;
    // Only one core executes at a time. SIO callbacks yield while their peer catches up.
    for (unsigned step = 0; step < 250000; ++step) {
        if (first->frameCounter(first) != initial[0] && second->frameCounter(second) != initial[1]) {
            return true;
        }
        uint32_t firstTime = mTimingCurrentTime(first->timing);
        uint32_t secondTime = mTimingCurrentTime(second->timing);
        if ((link->asleep[0] && link->asleep[1]) || firstTime - startedAt[0] >= firstLimit
                || secondTime - startedAt[1] >= secondLimit) {
            return false;
        }
        int port = link->asleep[0] || (!link->asleep[1] && (int32_t) (secondTime - firstTime) < 0) ? 1 : 0;
        struct mCore* core = link->ports[port];
        core->runLoop(core);
    }
    return false;
}

uint64_t touEmuChecksumBytes(uint64_t hash, const void* data, size_t size) {
    const uint8_t* bytes = data;
    for (size_t i = 0; i < size; ++i) {
        hash = (hash ^ bytes[i]) * UINT64_C(1099511628211);
    }
    return hash;
}

uint64_t touEmuLinkChecksum(const struct TouEmuLink* link, uint64_t hash) {
    // Include the cable scheduler without hashing runtime pointers or struct padding.
    const struct mLockstep* bus = link->gba ? &link->bus.gba.d : &link->bus.gb.d;
    const int32_t common[] = {
        bus->attached, bus->transferActive, bus->transferCycles, link->waitingMask,
        link->cyclesPosted[0], link->cyclesPosted[1], link->asleep[0], link->asleep[1]
    };
    hash = touEmuChecksumBytes(hash, common, sizeof(common));
    if (link->gba) {
        const struct GBASIOLockstepNode* n = link->nodes.gba;
        const int32_t state[] = {
            link->bus.gba.attachedMulti, link->bus.gba.attachedNormal,
            n[0].nextEvent, n[0].eventDiff, n[0].mode, n[0].normalSO, n[0].transferFinished,
            n[1].nextEvent, n[1].eventDiff, n[1].mode, n[1].normalSO, n[1].transferFinished
        };
        hash = touEmuChecksumBytes(hash, state, sizeof(state));
        hash = touEmuChecksumBytes(hash, link->bus.gba.multiRecv, sizeof(link->bus.gba.multiRecv));
        return touEmuChecksumBytes(hash, link->bus.gba.normalRecv, sizeof(link->bus.gba.normalRecv));
    }
    const struct GBSIOLockstepNode* n = link->nodes.gb;
    const int32_t state[] = {
        link->bus.gb.masterClaimed, n[0].id, n[0].nextEvent, n[0].eventDiff, n[0].transferFinished,
        n[1].id, n[1].nextEvent, n[1].eventDiff, n[1].transferFinished
    };
    hash = touEmuChecksumBytes(hash, state, sizeof(state));
    return touEmuChecksumBytes(hash, link->bus.gb.pendingSB, sizeof(link->bus.gb.pendingSB));
}

void touEmuLinkClose(struct TouEmuLink* link) {
    for (int i = 0; i < 2; ++i) {
        if (link->gba) {
            struct GBA* gba = link->ports[i]->board;
            GBASIOSetDriver(&gba->sio, NULL, SIO_MULTI);
            GBASIOSetDriver(&gba->sio, NULL, SIO_NORMAL_32);
        } else {
            struct GB* gb = link->ports[i]->board;
            GBSIOSetDriver(&gb->sio, NULL);
        }
    }
    mLockstepDeinit(lockstep(link));
    free(link);
}
