/* SPDX-License-Identifier: MIT */
#ifndef TOUEMU_MGBA_LINK_H
#define TOUEMU_MGBA_LINK_H

#include <mgba/core/core.h>

struct TouEmuLink;
struct TouEmuLink* touEmuLinkOpen(struct mCore* first, struct mCore* second);
bool touEmuLinkRunFrame(struct TouEmuLink* link, uint32_t firstKeys, uint32_t secondKeys);
uint64_t touEmuLinkChecksum(const struct TouEmuLink* link, uint64_t hash);
uint64_t touEmuChecksumBytes(uint64_t hash, const void* data, size_t size);
void touEmuLinkClose(struct TouEmuLink* link);

#endif
