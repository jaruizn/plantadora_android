cmake_minimum_required(VERSION 3.22.1)
project("plantadora")

add_library(
    plantadora
    SHARED
    native-security.cpp
    SerialPort.c
)

find_library(log-lib log)

target_link_libraries(
    plantadora
    ${log-lib}
)
