# Distributed under the OSI-approved BSD 3-Clause License.  See accompanying
# file Copyright.txt or https://cmake.org/licensing for details.

cmake_minimum_required(VERSION 3.5)

if("/tmp/touemu-part1-sources/mgba-0.10.5.tar.gz" STREQUAL "")
  message(FATAL_ERROR "LOCAL can't be empty")
endif()

if(NOT EXISTS "/tmp/touemu-part1-sources/mgba-0.10.5.tar.gz")
  message(FATAL_ERROR "File not found: /tmp/touemu-part1-sources/mgba-0.10.5.tar.gz")
endif()

if("SHA256" STREQUAL "")
  message(WARNING "File will not be verified since no URL_HASH specified")
  return()
endif()

if("91d6fbd32abcbdf030d58d3f562de25ebbc9d56040d513ff8e5c19bee9dacf14" STREQUAL "")
  message(FATAL_ERROR "EXPECT_VALUE can't be empty")
endif()

message(STATUS "verifying file...
     file='/tmp/touemu-part1-sources/mgba-0.10.5.tar.gz'")

file("SHA256" "/tmp/touemu-part1-sources/mgba-0.10.5.tar.gz" actual_value)

if(NOT "${actual_value}" STREQUAL "91d6fbd32abcbdf030d58d3f562de25ebbc9d56040d513ff8e5c19bee9dacf14")
  message(FATAL_ERROR "error: SHA256 hash of
  /tmp/touemu-part1-sources/mgba-0.10.5.tar.gz
does not match expected value
  expected: '91d6fbd32abcbdf030d58d3f562de25ebbc9d56040d513ff8e5c19bee9dacf14'
    actual: '${actual_value}'
")
endif()

message(STATUS "verifying file... done")
