cmake_minimum_required(VERSION 3.22)
project(funnytool_matcher C)

add_library(funnytool_matcher SHARED matcher.c matcher_gpu.c)
set_target_properties(funnytool_matcher PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED YES)
target_compile_options(funnytool_matcher PRIVATE -O3 -Wall -Wextra -Werror -fvisibility=hidden)
target_link_libraries(funnytool_matcher PRIVATE EGL GLESv3 jnigraphics m)
