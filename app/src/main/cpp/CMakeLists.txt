cmake_minimum_required(VERSION 3.22.1)
project(bilianime4k_lsfg LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

add_library(volk STATIC vendor/volk/volk.c)
target_include_directories(volk PUBLIC vendor/volk)
target_compile_definitions(volk PUBLIC VK_USE_PLATFORM_ANDROID_KHR)
add_subdirectory(vendor/framegen EXCLUDE_FROM_ALL)

add_library(bilianime4k_lsfg SHARED lsfg_bridge.cpp)
target_link_libraries(bilianime4k_lsfg PRIVATE lsfg-vk-framegen android EGL GLESv3 log dl)
