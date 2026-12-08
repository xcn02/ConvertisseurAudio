cmake_minimum_required(VERSION 3.22.1)
project(voice_rnnoise LANGUAGES C CXX)
include(FetchContent)
FetchContent_Declare(rnnoise
  URL https://github.com/xiph/rnnoise/releases/download/v0.2/rnnoise-0.2.tar.gz
  URL_HASH SHA256=90fce4b00b9ff24c08dbfe31b82ffd43bae383d85c5535676d28b0a2b11c0d37)
FetchContent_GetProperties(rnnoise)
if(NOT rnnoise_POPULATED)
  FetchContent_Populate(rnnoise)
endif()
set(RN ${rnnoise_SOURCE_DIR})
# RNNoise v0.2 upstream build fix, commit 372f7b4.
# Apply once per extracted source tree; keep the release model data intact.
set(RN_FIX_URL "https://github.com/xiph/rnnoise/commit/372f7b4b76cde4ca1ec4605353dd17898a99de38.patch")
set(RN_FIX_FILE "${CMAKE_CURRENT_BINARY_DIR}/rnnoise-build-fix.patch")
if(NOT EXISTS "${RN}/.upstream-build-fix-372f7b4")
  find_program(PATCH_EXECUTABLE patch)
  find_program(GIT_EXECUTABLE git)
  file(DOWNLOAD "${RN_FIX_URL}" "${RN_FIX_FILE}" TLS_VERIFY ON STATUS RN_DOWNLOAD_STATUS)
  list(GET RN_DOWNLOAD_STATUS 0 RN_DOWNLOAD_CODE)
  if(NOT RN_DOWNLOAD_CODE EQUAL 0)
    message(FATAL_ERROR "RNNoise patch download failed: ${RN_DOWNLOAD_STATUS}")
  endif()
  if(PATCH_EXECUTABLE)
    execute_process(COMMAND "${PATCH_EXECUTABLE}" -p1 --batch --forward -i "${RN_FIX_FILE}"
      WORKING_DIRECTORY "${RN}" RESULT_VARIABLE RN_PATCH_RESULT)
  elseif(GIT_EXECUTABLE)
    execute_process(COMMAND "${GIT_EXECUTABLE}" apply --ignore-whitespace "${RN_FIX_FILE}"
      WORKING_DIRECTORY "${RN}" RESULT_VARIABLE RN_PATCH_RESULT)
  else()
    message(FATAL_ERROR "Neither patch nor git executable found")
  endif()
  if(NOT RN_PATCH_RESULT EQUAL 0)
    message(FATAL_ERROR "RNNoise upstream patch could not be applied: ${RN_PATCH_RESULT}")
  endif()
  file(WRITE "${RN}/.upstream-build-fix-372f7b4" "Applied upstream compilation fix\n")
endif()
add_library(voice_rnnoise SHARED bridge.c
  ${RN}/src/denoise.c ${RN}/src/rnn.c ${RN}/src/pitch.c
  ${RN}/src/kiss_fft.c ${RN}/src/celt_lpc.c ${RN}/src/nnet.c
  ${RN}/src/nnet_default.c ${RN}/src/parse_lpcnet_weights.c
  ${RN}/src/rnnoise_data.c ${RN}/src/rnnoise_tables.c)
target_include_directories(voice_rnnoise PRIVATE ${RN}/include ${RN}/src)
target_compile_options(voice_rnnoise PRIVATE -O2)
target_link_libraries(voice_rnnoise PRIVATE m)

set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(WHISPER_CURL OFF CACHE BOOL "" FORCE)
set(WHISPER_SDL2 OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)

FetchContent_Declare(whisper
  URL https://github.com/ggml-org/whisper.cpp/archive/refs/tags/v1.7.6.tar.gz)
FetchContent_MakeAvailable(whisper)

add_library(whisper_jni SHARED whisper_bridge.cpp)
set_target_properties(whisper_jni PROPERTIES CXX_STANDARD 17 CXX_STANDARD_REQUIRED ON)
target_include_directories(whisper_jni PRIVATE ${whisper_SOURCE_DIR}/include ${whisper_SOURCE_DIR}/ggml/include)
target_compile_options(whisper_jni PRIVATE -O2)
target_link_libraries(whisper_jni PRIVATE whisper log)
