cmake_minimum_required(VERSION 3.22.1)
project("bookscan_engine")

add_library(bookscan_engine SHARED bookscan_engine.cpp)

find_library(jnigraphics-lib jnigraphics)
find_library(log-lib log)

target_link_libraries(bookscan_engine ${jnigraphics-lib} ${log-lib})
