# Distributed under the OSI-approved BSD 3-Clause License.  See accompanying
# file Copyright.txt or https://cmake.org/licensing for details.

cmake_minimum_required(VERSION 3.5)

file(MAKE_DIRECTORY
  "/home/silviofrancisco/IdeaProjects/TouEmu/TouEmu-MultiConsoles-emulator/core/target/native/_deps/mgba-src"
  "/home/silviofrancisco/IdeaProjects/TouEmu/TouEmu-MultiConsoles-emulator/core/target/native/_deps/mgba-build"
  "/home/silviofrancisco/IdeaProjects/TouEmu/TouEmu-MultiConsoles-emulator/core/target/native/_deps/mgba-subbuild/mgba-populate-prefix"
  "/home/silviofrancisco/IdeaProjects/TouEmu/TouEmu-MultiConsoles-emulator/core/target/native/_deps/mgba-subbuild/mgba-populate-prefix/tmp"
  "/home/silviofrancisco/IdeaProjects/TouEmu/TouEmu-MultiConsoles-emulator/core/target/native/_deps/mgba-subbuild/mgba-populate-prefix/src/mgba-populate-stamp"
  "/home/silviofrancisco/IdeaProjects/TouEmu/TouEmu-MultiConsoles-emulator/core/target/native/_deps/mgba-subbuild/mgba-populate-prefix/src"
  "/home/silviofrancisco/IdeaProjects/TouEmu/TouEmu-MultiConsoles-emulator/core/target/native/_deps/mgba-subbuild/mgba-populate-prefix/src/mgba-populate-stamp"
)

set(configSubDirs )
foreach(subDir IN LISTS configSubDirs)
    file(MAKE_DIRECTORY "/home/silviofrancisco/IdeaProjects/TouEmu/TouEmu-MultiConsoles-emulator/core/target/native/_deps/mgba-subbuild/mgba-populate-prefix/src/mgba-populate-stamp/${subDir}")
endforeach()
if(cfgdir)
  file(MAKE_DIRECTORY "/home/silviofrancisco/IdeaProjects/TouEmu/TouEmu-MultiConsoles-emulator/core/target/native/_deps/mgba-subbuild/mgba-populate-prefix/src/mgba-populate-stamp${cfgdir}") # cfgdir has leading slash
endif()
