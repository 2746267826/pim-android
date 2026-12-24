cmake_minimum_required(VERSION 3.22.1)
project(pim_opus_jni C)

add_library(pim_opus_jni SHARED pinned_opus_jni.c)
target_link_libraries(pim_opus_jni PRIVATE ${CMAKE_DL_LIBS})
