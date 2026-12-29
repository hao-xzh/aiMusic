# just_audio_windows 0.2.4 reads clipping times from the URI child. They are
# properties of the wrapper, and can be 64-bit microseconds. Patch a build
# copy only, keeping the user's shared pub cache and other projects intact.
get_target_property(audio_dir just_audio_windows_plugin SOURCE_DIR)
get_target_property(smtc_dir audio_service_win_plugin SOURCE_DIR)
set(fixed_dir "${CMAKE_CURRENT_BINARY_DIR}/pipo_audio")
file(MAKE_DIRECTORY "${fixed_dir}")
# Normalize the upstream sources before applying the version-specific
# WinRT changes. Never write through Flutter's pub cache symlinks.
find_package(Git REQUIRED)
set(audio_patch "${CMAKE_CURRENT_LIST_DIR}/windows_audio.patch")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
  "${audio_patch}" "${audio_dir}/player.hpp" "${audio_dir}/just_audio_windows_plugin.cpp"
  "${smtc_dir}/smtc_session.cpp")
foreach(source player.hpp just_audio_windows_plugin.cpp)
  file(READ "${audio_dir}/${source}" original)
  file(WRITE "${fixed_dir}/${source}" "${original}")
endforeach()
file(READ "${smtc_dir}/smtc_session.cpp" smtc)
file(WRITE "${fixed_dir}/smtc_session.cpp" "${smtc}")
execute_process(
  COMMAND "${GIT_EXECUTABLE}" apply --no-index --whitespace=nowarn "${audio_patch}"
  WORKING_DIRECTORY "${fixed_dir}" RESULT_VARIABLE patch_error)
file(READ "${fixed_dir}/player.hpp" player)
if(NOT patch_error EQUAL 0 OR NOT player MATCHES "void Subscribe[(][)]")
  message(FATAL_ERROR "Review the just_audio_windows 0.2.4 and audio_service_win 0.1.1 patches")
endif()
foreach(field start end)
  set(before "std::get_if<int32_t>(ValueOrNull(*child, \"${field}\"))")
  string(FIND "${player}" "${before}" found)
  if(found EQUAL -1)
    message(FATAL_ERROR "Review the Windows clip fix for the new just_audio_windows version")
  endif()
  string(REPLACE "${before}" "ValueOrNull(source, \"${field}\")" player "${player}")
endforeach()
string(REPLACE "auto start = 0;" "int64_t start = 0;" player "${player}")
string(REPLACE "startUs != nullptr" "startUs && !startUs->IsNull()" player "${player}")
string(REPLACE "endUs != nullptr" "endUs && !endUs->IsNull()" player "${player}")
string(REPLACE "start = *startUs;" "start = startUs->LongValue();" player "${player}")
string(REPLACE "*endUs - start" "endUs->LongValue() - start" player "${player}")
string(REPLACE "std::get_if<int>(ValueOrNull(*args, \"initialPosition\"))"
  "ValueOrNull(*args, \"initialPosition\")" player "${player}")
string(REPLACE "initialPosition != nullptr" "initialPosition && !initialPosition->IsNull() && initialPosition->LongValue() > 0" player "${player}")
string(REPLACE "seekToPosition(*initialPosition)" "seekToPosition(initialPosition->LongValue())" player "${player}")
file(WRITE "${fixed_dir}/player.hpp" "${player}")
target_include_directories(just_audio_windows_plugin PRIVATE "${audio_dir}" "${CMAKE_CURRENT_LIST_DIR}")
set_property(TARGET just_audio_windows_plugin PROPERTY SOURCES
  "${fixed_dir}/just_audio_windows_plugin.cpp")

# SMTC can be absent even when playback is available. Route missing interfaces
# through the plugin's existing Guarded handler before publishing the title.
get_target_property(smtc_sources audio_service_win_plugin SOURCES)
list(TRANSFORM smtc_sources REPLACE "^smtc_session[.]cpp$" "${fixed_dir}/smtc_session.cpp")
if(NOT "${fixed_dir}/smtc_session.cpp" IN_LIST smtc_sources)
  message(FATAL_ERROR "Review audio_service_win sources")
endif()
target_include_directories(audio_service_win_plugin PRIVATE "${smtc_dir}")
set_property(TARGET audio_service_win_plugin PROPERTY SOURCES "${smtc_sources}")
