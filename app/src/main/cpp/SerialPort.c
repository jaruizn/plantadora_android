/*
 * Copyright 2009-2011 Cedric Priscal
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include <termios.h>
#include <unistd.h>
#include <sys/types.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <poll.h>
#include <errno.h>
#include <string.h>
#include <stdbool.h>
#include <jni.h>

#include "SerialPort.h"

#include "android/log.h"

static const char *TAG = "serial_port";

#define DEBUG  0

#if DEBUG
#define LOGI(fmt, args...) __android_log_print(ANDROID_LOG_INFO,  TAG, fmt, ##args)
#define LOGD(fmt, args...) __android_log_print(ANDROID_LOG_DEBUG, TAG, fmt, ##args)
#define LOGE(fmt, args...) __android_log_print(ANDROID_LOG_ERROR, TAG, fmt, ##args)
#else
#define LOGI(fmt, args...) do {} while (0)
#define LOGD(fmt, args...) do {} while (0)
#define LOGE(fmt, args...) __android_log_print(ANDROID_LOG_ERROR, TAG, fmt, ##args)
#endif

static speed_t getBaudrate(jint baudrate) {
    switch (baudrate) {
        case 0:
            return B0;
        case 50:
            return B50;
        case 75:
            return B75;
        case 110:
            return B110;
        case 134:
            return B134;
        case 150:
            return B150;
        case 200:
            return B200;
        case 300:
            return B300;
        case 600:
            return B600;
        case 1200:
            return B1200;
        case 1800:
            return B1800;
        case 2400:
            return B2400;
        case 4800:
            return B4800;
        case 9600:
            return B9600;
        case 19200:
            return B19200;
        case 38400:
            return B38400;
        case 57600:
            return B57600;
        case 115200:
            return B115200;
        case 230400:
            return B230400;
        case 460800:
            return B460800;
        case 500000:
            return B500000;
        case 576000:
            return B576000;
        case 921600:
            return B921600;
        case 1000000:
            return B1000000;
        case 1152000:
            return B1152000;
        case 1500000:
            return B1500000;
        case 2000000:
            return B2000000;
        case 2500000:
            return B2500000;
        case 3000000:
            return B3000000;
        case 3500000:
            return B3500000;
        case 4000000:
            return B4000000;
        default:
            return -1;
    }
}

static speed_t getIntermediateBaudrate(speed_t targetSpeed) {
    return (targetSpeed == B38400) ? B115200 : B38400;
}

static void resetDriverBaudrateWithReopen(const char *path, speed_t targetSpeed, int flags) {
    /*
     * Linux tty_std_termios inicializa c_cflag a B38400 por defecto. Algunos drivers USB-serie
     * (p. ej. WCH /dev/ttyWCH0) omiten reprogramar el divisor hardware si el baudrate nuevo
     * coincide con tty->termios, o requieren un ciclo real de cierre/reapertura para que el
     * cambio de velocidad surta efecto en el chip tras el arranque.
     */
    int resetFd = open(path, O_RDWR | O_NOCTTY | flags);
    if (resetFd < 0) {
        return;
    }

    struct termios resetCfg;
    if (tcgetattr(resetFd, &resetCfg) == 0) {
        speed_t intermediateSpeed = getIntermediateBaudrate(targetSpeed);
        cfmakeraw(&resetCfg);
        resetCfg.c_cflag |= CLOCAL | CREAD;
        resetCfg.c_cflag &= ~CSIZE;
        resetCfg.c_cflag |= CS8;
        resetCfg.c_cflag &= ~PARENB;
        resetCfg.c_cflag &= ~CSTOPB;
        resetCfg.c_cflag &= ~CRTSCTS;
        cfsetispeed(&resetCfg, intermediateSpeed);
        cfsetospeed(&resetCfg, intermediateSpeed);
        tcsetattr(resetFd, TCSAFLUSH, &resetCfg);
        usleep(50000);
    }
    close(resetFd);
    usleep(50000);
}

bool configPort(const char *path, int baudrate) {
    int fd;
    speed_t speed;

    speed = getBaudrate(baudrate);
    if (speed == (speed_t)-1) {
        LOGE("Invalid baudrate: %d", baudrate);
        return false;
    }

    resetDriverBaudrateWithReopen(path, speed, 0);

    LOGD("Opening serial port %s with flags 0x%x", path, O_RDWR | O_NOCTTY);
    fd = open(path, O_RDWR | O_NOCTTY);
    LOGD("open() fd = %d %d", fd, errno);
    if (fd == -1) {
        LOGE("Cannot open port %s: errno=%d", path, errno);
        return false;
    }

    {
        struct termios cfg;
        if (tcgetattr(fd, &cfg)) {
            LOGE("tcgetattr() failed: errno=%d", errno);
            close(fd);
            return false;
        }

        cfmakeraw(&cfg);
        cfg.c_cflag |= CLOCAL | CREAD;
        cfg.c_cflag &= ~CSIZE;
        cfg.c_cflag |= CS8;
        cfg.c_cflag &= ~PARENB;
        cfg.c_cflag &= ~CSTOPB;
        cfg.c_cflag &= ~CRTSCTS;
        cfsetispeed(&cfg, speed);
        cfsetospeed(&cfg, speed);

        if (tcsetattr(fd, TCSAFLUSH, &cfg)) {
            LOGE("tcsetattr() failed: errno=%d", errno);
            close(fd);
            return false;
        }
        usleep(30000);
        tcflush(fd, TCIOFLUSH);
    }

    close(fd);
    return true;
}

bool configPortCanonical(const char *path, int baudrate) {
    int fd;
    speed_t speed;

    /* Check arguments */
    {
        speed = getBaudrate(baudrate);
        if (speed == -1) {
            /* TODO: throw an exception */
            LOGD("Invalid baudrate");
            return false;
        }
    }

    /* Opening device */
    {
        LOGD("Opening serial port %s with flags 0x%x", path, O_RDWR);
        fd = open(path, O_RDWR);
        LOGD("open() fd = %d %d", fd, errno);
        if (fd == -1)
        {
            /* Throw an exception */
            LOGE("Cannot open port");
            /* TODO: throw an exception */
            return false;
        }
    }

    /* Configure device */
    {
        struct termios cfg;
        LOGD("Configuring serial port");
        if (tcgetattr(fd, &cfg))
        {
            LOGD("tcgetattr() failed");
            close(fd);
            /* TODO: throw an exception */
            return false;
        }
        LOGD("tcgetattr() succeded");

        cfmakeraw(&cfg);
        cfsetispeed(&cfg, speed);
        cfsetospeed(&cfg, speed);

        cfg.c_cflag |= CLOCAL | CREAD;
        cfg.c_cflag &= ~CSIZE;
        cfg.c_cflag |= CS8;         /* 8-bit characters */
        cfg.c_cflag &= ~PARENB;     /* no parity bit */
        cfg.c_cflag &= ~CSTOPB;     /* only need 1 stop bit */
        cfg.c_cflag &= ~CRTSCTS;    /* no hardware flowcontrol */

        cfg.c_lflag |= ICANON | ISIG;  /* canonical input */
        cfg.c_lflag &= ~(ECHO | ECHOE | ECHONL | IEXTEN);

        cfg.c_iflag &= ~IGNCR;  /* preserve carriage return */
        cfg.c_iflag &= ~INPCK;
        cfg.c_iflag &= ~(INLCR | ICRNL | IUCLC | IMAXBEL);
        cfg.c_iflag &= ~(IXON | IXOFF | IXANY);   /* no SW flowcontrol */

        cfg.c_oflag &= ~OPOST;

        cfg.c_cc[VEOL] = 0;
        cfg.c_cc[VEOL2] = 0;
        cfg.c_cc[VEOF] = 0x04;

        if (tcsetattr(fd, TCSANOW, &cfg))
        {
            LOGD("tcsetattr() failed");
            close(fd);
            /* TODO: throw an exception */
            return false;
        }
        LOGD("tcsetattr() succeded");
    }

    close(fd);
    return true;
}

int openPort(const char *path, int baudrate, int flags) {

    speed_t speed;
    int fd;

    /* Check arguments */
    {
        speed = getBaudrate(baudrate);
        if (speed == -1) {
            /* TODO: throw an exception */
            LOGE("Invalid baudrate");
            return -1;
        }
    }

    /* Opening device */
    {
//        LOGD("Opening serial port %s with flags 0x%x", path_utf, O_RDWR | O_NONBLOCK | flags);
        fd = open(path, O_RDWR | flags);
        LOGD("open(%s) fd = %d", path, fd);
        if (fd == -1) {
            /* Throw an exception */
            LOGE("Cannot open port");
            /* TODO: throw an exception */
            return -1;
        }
    }


    /* Configure device */
    {
        struct termios cfg;
//        LOGD("Configuring serial port");
        int ret = tcgetattr(fd, &cfg);
        if (ret) {
            LOGE("tcgetattr() failed %d", ret);
            close(fd);
            /* TODO: throw an exception */
            return -1;
        }

        cfmakeraw(&cfg);
        cfsetispeed(&cfg, speed);
        cfsetospeed(&cfg, speed);
        cfg.c_cc[VTIME] = 0;
        cfg.c_cc[VMIN] = 1;

        if (tcsetattr(fd, TCSANOW, &cfg)) {
            LOGE("tcsetattr() failed");
            close(fd);
            /* TODO: throw an exception */
            return -1;
        }
    }

    return fd;
}

int openPortCanonical(const char *path, int baudrate, int flags) {
    speed_t speed;
    int fd;

    speed = getBaudrate(baudrate);
    if (speed == (speed_t)-1) {
        LOGE("Invalid baudrate: %d", baudrate);
        return -1;
    }

    resetDriverBaudrateWithReopen(path, speed, flags);

    fd = open(path, O_RDWR | O_NOCTTY | flags);
    LOGD("open(%s) fd = %d", path, fd);
    if (fd == -1) {
        LOGE("Cannot open port %s: errno=%d", path, errno);
        return -1;
    }

    {
        struct termios cfg;
        LOGD("Configuring serial port");
        if (tcgetattr(fd, &cfg)) {
            LOGE("tcgetattr() failed: errno=%d", errno);
            close(fd);
            return -1;
        }
        LOGD("tcgetattr() succeded");

        cfmakeraw(&cfg);

        cfg.c_cflag |= CLOCAL | CREAD;
        cfg.c_cflag &= ~CSIZE;
        cfg.c_cflag |= CS8;         /* 8-bit characters */
        cfg.c_cflag &= ~PARENB;     /* no parity bit */
        cfg.c_cflag &= ~CSTOPB;     /* only need 1 stop bit */
        cfg.c_cflag &= ~CRTSCTS;    /* no hardware flowcontrol */

        cfg.c_lflag |= ICANON;      /* canonical input */
        cfg.c_lflag &= ~(ISIG | ECHO | ECHOE | ECHONL | IEXTEN);

        cfg.c_iflag &= ~IGNCR;  /* preserve carriage return */
        cfg.c_iflag &= ~INPCK;
        cfg.c_iflag &= ~(INLCR | ICRNL | IUCLC | IMAXBEL);
        cfg.c_iflag &= ~(IXON | IXOFF | IXANY);   /* no SW flowcontrol */

        cfg.c_oflag &= ~OPOST;

        cfg.c_cc[VEOL] = 0;
        cfg.c_cc[VEOL2] = 0;
        cfg.c_cc[VEOF] = 0x04;

        cfg.c_cc[VTIME] = 20; // 2s
        cfg.c_cc[VMIN]  = 0;

        cfsetispeed(&cfg, speed);
        cfsetospeed(&cfg, speed);

        if (tcsetattr(fd, TCSAFLUSH, &cfg)) {
            LOGE("tcsetattr() failed: errno=%d", errno);
            close(fd);
            return -1;
        }
        usleep(30000);
        tcflush(fd, TCIOFLUSH);
        LOGD("tcsetattr() succeded");
    }

    return fd;
}

jobject fdToJavaFileDescriptor(JNIEnv *env, int fd) {
    jobject mFileDescriptor;

    /* Create a corresponding file descriptor */
    {
        jclass cFileDescriptor = (*env)->FindClass(env, "java/io/FileDescriptor");
        jmethodID iFileDescriptor = (*env)->GetMethodID(env, cFileDescriptor, "<init>", "()V");
        jfieldID descriptorID = (*env)->GetFieldID(env, cFileDescriptor, "descriptor", "I");
        mFileDescriptor = (*env)->NewObject(env, cFileDescriptor, iFileDescriptor);
        (*env)->SetIntField(env, mFileDescriptor, descriptorID, (jint) fd);
    }
    return mFileDescriptor;
}

void get_date(jbyte *chars) {
}

JNIEXPORT jboolean JNICALL
Java_com_agrocontrol_plantadora_data_hardware_NativeSerialPort_configPort(
        JNIEnv *env, jobject thiz, jstring path, jint speed) {
    jboolean iscopy;
    const char *path_utf = (*env)->GetStringUTFChars(env, path, &iscopy);
    bool res = configPort(path_utf, speed);
    (*env)->ReleaseStringUTFChars(env, path, path_utf);
    return (jboolean) res;
}

JNIEXPORT jint JNICALL
Java_com_agrocontrol_plantadora_data_hardware_NativeSerialPort_serialOpenCanonical(
        JNIEnv *env, jobject thiz, jstring path, jint baudrate, jint flags) {
    jboolean iscopy;
    const char *path_utf = (*env)->GetStringUTFChars(env, path, &iscopy);
    int fd = openPortCanonical(path_utf, baudrate, flags);
    (*env)->ReleaseStringUTFChars(env, path, path_utf);
    return fd;
}

JNIEXPORT jint JNICALL
Java_com_agrocontrol_plantadora_data_hardware_NativeSerialPort_serialReadGps(
        JNIEnv *env, jobject thiz, jint fd, jbyteArray jBuff) {
    struct pollfd pfd;
    pfd.fd = fd;
    pfd.events = POLLIN;
    pfd.revents = 0;

    int pret = poll(&pfd, 1, 2000);
    if (pret == 0) {
        return 0;
    }
    if (pret < 0) {
        if (errno == EINTR) return 0;
        return -1;
    }
    if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
        return -1;
    }

    jsize length = (*env)->GetArrayLength(env, jBuff);
    if (length <= 1) {
        return -1;
    }
    jbyte *chars = (*env)->GetByteArrayElements(env, jBuff, NULL);
    if (chars == NULL) {
        return -1;
    }

    int n = read(fd, chars, length - 1);
    if (n > 0) {
        get_date(chars);
        chars[n] = 0;
        n++;
    } else if (n == 0) {
        tcflush(fd, TCIFLUSH);
    }
    (*env)->ReleaseByteArrayElements(env, jBuff, chars, 0);

    return n;
}

JNIEXPORT jint JNICALL
Java_com_agrocontrol_plantadora_data_hardware_NativeSerialPort_serialWrite(
        JNIEnv *env, jobject thiz, jint fd, jbyteArray jBuff) {
    jsize length = (*env)->GetArrayLength(env, jBuff);
    jbyte *chars = (*env)->GetByteArrayElements(env, jBuff, NULL);

    int total = 0;
    while (total < length) {
        int n = write(fd, chars + total, length - total);
        if (n <= 0) {
            (*env)->ReleaseByteArrayElements(env, jBuff, chars, JNI_ABORT);
            return -1;
        }
        total += n;
    }

    (*env)->ReleaseByteArrayElements(env, jBuff, chars, JNI_ABORT);
    return total;
}

JNIEXPORT void JNICALL
Java_com_agrocontrol_plantadora_data_hardware_NativeSerialPort_serialClose(
        JNIEnv *env, jobject thiz, jint fd) {
    close(fd);
}
