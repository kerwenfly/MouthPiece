/**
 *
 * @copyright Copyright 2021 Espressif Systems (Shanghai) Co. Ltd.
 *
 *      Licensed under the Apache License, Version 2.0 (the "License");
 *      you may not use this file except in compliance with the License.
 *      You may obtain a copy of the License at
 *
 *               http://www.apache.org/licenses/LICENSE-2.0
 *
 *      Unless required by applicable law or agreed to in writing, software
 *      distributed under the License is distributed on an "AS IS" BASIS,
 *      WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *      See the License for the specific language governing permissions and
 *      limitations under the License.
 */

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <inttypes.h>

#include "bsp_board.h"
#include "driver/i2s_std.h"
#include "driver/gpio.h"
#include "driver/spi_common.h"
#include "driver/sdmmc_host.h"
#include "esp_err.h"
#include "esp_log.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/semphr.h"
#include "esp_vfs_fat.h"
#include "sdmmc_cmd.h"

#define ADC_I2S_CHANNEL 2

static sdmmc_card_t *card = NULL;
static const char *TAG = "board";

static i2s_chan_handle_t rx_handle = NULL; // I2S rx channel handler
static i2s_chan_handle_t tx_handle = NULL; // I2S tx channel handler
static SemaphoreHandle_t s_i2s_tx_mutex = NULL;

static esp_err_t bsp_i2s_init(i2s_port_t i2s_num, uint32_t sample_rate, int channel_format, int bits_per_chan)
{
    if (tx_handle != NULL || rx_handle != NULL)
    {
        return ESP_ERR_INVALID_STATE;
    }

    i2s_chan_config_t chan_cfg = I2S_CHANNEL_DEFAULT_CONFIG(i2s_num, I2S_ROLE_MASTER);
    // 无数据可发时清空 TX DMA 缓冲，避免重复播放最后一个缓冲（表现为提示音尾音循环）
    chan_cfg.auto_clear_after_cb = true;
    esp_err_t ret = i2s_new_channel(&chan_cfg, &tx_handle, &rx_handle);
    if (ret != ESP_OK)
    {
        ESP_LOGE(TAG, "i2s_new_channel failed: %s", esp_err_to_name(ret));
        tx_handle = NULL;
        rx_handle = NULL;
        return ret;
    }

    i2s_std_config_t std_cfg = I2S_CONFIG_DEFAULT(sample_rate, channel_format, bits_per_chan);
    ret = i2s_channel_init_std_mode(tx_handle, &std_cfg);
    if (ret != ESP_OK)
    {
        ESP_LOGE(TAG, "I2S TX init failed: %s", esp_err_to_name(ret));
        goto fail;
    }
    ret = i2s_channel_init_std_mode(rx_handle, &std_cfg);
    if (ret != ESP_OK)
    {
        ESP_LOGE(TAG, "I2S RX init failed: %s", esp_err_to_name(ret));
        goto fail;
    }
    ret = i2s_channel_enable(tx_handle);
    if (ret != ESP_OK)
    {
        ESP_LOGE(TAG, "I2S TX enable failed: %s", esp_err_to_name(ret));
        goto fail;
    }
    ret = i2s_channel_enable(rx_handle);
    if (ret != ESP_OK)
    {
        ESP_LOGE(TAG, "I2S RX enable failed: %s", esp_err_to_name(ret));
        goto fail;
    }

    if (s_i2s_tx_mutex == NULL)
    {
        s_i2s_tx_mutex = xSemaphoreCreateMutex();
        if (s_i2s_tx_mutex == NULL)
        {
            ret = ESP_ERR_NO_MEM;
            goto fail;
        }
    }
    return ESP_OK;

fail:
    if (rx_handle != NULL)
    {
        i2s_channel_disable(rx_handle);
        i2s_del_channel(rx_handle);
        rx_handle = NULL;
    }
    if (tx_handle != NULL)
    {
        i2s_channel_disable(tx_handle);
        i2s_del_channel(tx_handle);
        tx_handle = NULL;
    }
    return ret;
}

static esp_err_t bsp_i2s_deinit(i2s_port_t i2s_num)
{
    (void)i2s_num;
    if (s_i2s_tx_mutex != NULL)
    {
        xSemaphoreTake(s_i2s_tx_mutex, portMAX_DELAY);
    }
    if (rx_handle != NULL)
    {
        i2s_channel_disable(rx_handle);
        i2s_del_channel(rx_handle);
        rx_handle = NULL;
    }
    if (tx_handle != NULL)
    {
        i2s_channel_disable(tx_handle);
        i2s_del_channel(tx_handle);
        tx_handle = NULL;
    }
    if (s_i2s_tx_mutex != NULL)
    {
        xSemaphoreGive(s_i2s_tx_mutex);
        vSemaphoreDelete(s_i2s_tx_mutex);
        s_i2s_tx_mutex = NULL;
    }
    return ESP_OK;
}

esp_err_t bsp_get_feed_data(bool is_get_raw_channel, int16_t *buffer, int buffer_len)
{
    (void)is_get_raw_channel;
    if (rx_handle == NULL || buffer == NULL || buffer_len < 2)
    {
        return ESP_ERR_INVALID_ARG;
    }

    // 输出样本数（16bit）；只处理完整的双声道对，避免奇数越界
    size_t total_samples = ((size_t)buffer_len / sizeof(int16_t)) & ~(size_t)1;
    if (total_samples == 0)
    {
        return ESP_ERR_INVALID_SIZE;
    }

    // 固定大小分块缓冲，规避 VLA 与大栈帧：一次最多 128 对（256 个 32bit 槽 = 1KB）
    enum { RAW_CHUNK_SAMPLES = 256 };
    int32_t raw[RAW_CHUNK_SAMPLES];
    size_t done = 0;

    while (done < total_samples)
    {
        size_t chunk = total_samples - done;
        if (chunk > RAW_CHUNK_SAMPLES)
        {
            chunk = RAW_CHUNK_SAMPLES;
        }
        chunk &= ~(size_t)1;

        size_t bytes_read = 0;
        esp_err_t ret = i2s_channel_read(rx_handle, raw, chunk * sizeof(int32_t), &bytes_read, portMAX_DELAY);
        if (ret != ESP_OK)
        {
            ESP_LOGE(TAG, "i2s_channel_read failed: %s", esp_err_to_name(ret));
            return ret;
        }

        size_t samples_read = (bytes_read / sizeof(int32_t)) & ~(size_t)1;
        for (size_t i = 0; i < samples_read; i += 2)
        {
            // 左声道：24bit 麦克风数据提取到 16bit；右声道：16bit 回环数据
            buffer[done + i] = (int16_t)(raw[i] >> 14);
            buffer[done + i + 1] = (int16_t)(raw[i + 1] >> 16);
        }

        if (samples_read == 0)
        {
            return ESP_ERR_TIMEOUT;
        }
        done += samples_read;
    }

    return ESP_OK;
}

esp_err_t bsp_audio_play(const int16_t *data, int length, TickType_t ticks_to_wait)
{
    if (tx_handle == NULL || data == NULL || length <= 0)
    {
        return ESP_ERR_INVALID_ARG;
    }
    if (s_i2s_tx_mutex == NULL)
    {
        return ESP_ERR_INVALID_STATE;
    }

    // 分块交错写入（每块 128 mono 样本 -> 256 个 32bit 立体声槽 = 1KB），避免逐帧 malloc 且控制栈占用
    enum { PLAY_CHUNK_SAMPLES = 128 };
    int32_t stereo_chunk[PLAY_CHUNK_SAMPLES * 2];

    if (xSemaphoreTake(s_i2s_tx_mutex, portMAX_DELAY) != pdTRUE)
    {
        return ESP_ERR_TIMEOUT;
    }

    esp_err_t ret = ESP_OK;
    int offset = 0;
    while (offset < length && ret == ESP_OK)
    {
        int n = length - offset;
        if (n > PLAY_CHUNK_SAMPLES)
        {
            n = PLAY_CHUNK_SAMPLES;
        }

        // 左声道输出音频（16bit 左移到 32bit 槽高 16 位），右声道静音
        for (int i = 0; i < n; i++)
        {
            stereo_chunk[i * 2] = (int32_t)((uint32_t)(uint16_t)data[offset + i] << 16);
            stereo_chunk[i * 2 + 1] = 0;
        }

        size_t bytes_written = 0;
        size_t bytes_to_write = (size_t)n * 2 * sizeof(int32_t);
        ret = i2s_channel_write(tx_handle, stereo_chunk, bytes_to_write, &bytes_written, ticks_to_wait);
        if (ret == ESP_OK && bytes_written != bytes_to_write)
        {
            ret = ESP_ERR_TIMEOUT;
        }
        offset += n;
    }

    xSemaphoreGive(s_i2s_tx_mutex);
    return ret;
}

int bsp_get_feed_channel(void)
{
    return ADC_I2S_CHANNEL;
}

char *bsp_get_input_format(void)
{
    return (char *)"RM";
}

esp_err_t bsp_board_init(uint32_t sample_rate, int channel_format, int bits_per_chan)
{
    ESP_LOGI(TAG, "bsp_board_init: rate=%" PRIu32 " channel_format=%d bits=%d",
             sample_rate, channel_format, bits_per_chan);
    esp_err_t ret = bsp_i2s_init(I2S_NUM_1, sample_rate, channel_format, bits_per_chan);
    if (ret != ESP_OK)
    {
        ESP_LOGE(TAG, "bsp_i2s_init failed: %s", esp_err_to_name(ret));
    }
    return ret;
}

esp_err_t bsp_board_deinit(void)
{
    ESP_LOGI(TAG, "bsp_board_deinit");
    return bsp_i2s_deinit(I2S_NUM_1);
}

esp_err_t bsp_sdcard_init(char *mount_point, size_t max_files)
{
    if (NULL != card)
    {
        return ESP_ERR_INVALID_STATE;
    }

    /* Check if SD card is supported */
    if (!FUNC_SDMMC_EN && !FUNC_SDSPI_EN)
    {
        ESP_LOGE(TAG, "SDMMC and SDSPI not supported on this board!");
        return ESP_ERR_NOT_SUPPORTED;
    }
    if (mount_point == NULL || max_files == 0)
    {
        return ESP_ERR_INVALID_ARG;
    }

    esp_err_t ret_val = ESP_OK;

    esp_vfs_fat_sdmmc_mount_config_t mount_config = {
        .format_if_mount_failed = false,
        .max_files = max_files,
        .allocation_unit_size = 16 * 1024};

#if FUNC_SDMMC_EN
    sdmmc_host_t host = SDMMC_HOST_DEFAULT();
#else
    sdmmc_host_t host = SDSPI_HOST_DEFAULT();
    spi_bus_config_t bus_cfg = {
        .mosi_io_num = GPIO_SDSPI_MOSI,
        .miso_io_num = GPIO_SDSPI_MISO,
        .sclk_io_num = GPIO_SDSPI_SCLK,
        .quadwp_io_num = GPIO_NUM_NC,
        .quadhd_io_num = GPIO_NUM_NC,
        .max_transfer_sz = 4000,
    };
    ret_val = spi_bus_initialize((spi_host_device_t)host.slot, &bus_cfg, SPI_DMA_CH_AUTO);
    if (ret_val != ESP_OK)
    {
        ESP_LOGE(TAG, "Failed to initialize bus.");
        return ret_val;
    }
#endif

#if FUNC_SDMMC_EN
    sdmmc_slot_config_t slot_config = SDMMC_SLOT_CONFIG_DEFAULT();
    slot_config.width = SDMMC_BUS_WIDTH;
#if SOC_SDMMC_USE_GPIO_MATRIX
    slot_config.clk = GPIO_SDMMC_CLK;
    slot_config.cmd = GPIO_SDMMC_CMD;
    slot_config.d0 = GPIO_SDMMC_D0;
    slot_config.d1 = GPIO_SDMMC_D1;
    slot_config.d2 = GPIO_SDMMC_D2;
    slot_config.d3 = GPIO_SDMMC_D3;
#endif
    slot_config.cd = GPIO_SDMMC_DET;
    slot_config.flags |= SDMMC_SLOT_FLAG_INTERNAL_PULLUP;
#else
    sdspi_device_config_t slot_config = SDSPI_DEVICE_CONFIG_DEFAULT();
    slot_config.gpio_cs = GPIO_SDSPI_CS;
    slot_config.host_id = (spi_host_device_t)host.slot;
#endif

    /* get FAT filesystem on SD card registered in VFS. */
#if FUNC_SDMMC_EN
    ret_val = esp_vfs_fat_sdmmc_mount(mount_point, &host, &slot_config, &mount_config, &card);
#else
    ret_val = esp_vfs_fat_sdspi_mount(mount_point, &host, &slot_config, &mount_config, &card);
#endif

    if (ret_val != ESP_OK)
    {
        if (ret_val == ESP_FAIL)
        {
            ESP_LOGE(TAG, "Failed to mount filesystem.");
        }
        else
        {
            ESP_LOGE(TAG, "Failed to initialize the card (%s). "
                          "Make sure SD card lines have pull-up resistors in place.",
                     esp_err_to_name(ret_val));
        }
        return ret_val;
    }

    sdmmc_card_print_info(stdout, card);
    return ret_val;
}

esp_err_t bsp_sdcard_deinit(char *mount_point)
{
    if (mount_point == NULL || card == NULL)
    {
        return ESP_ERR_INVALID_STATE;
    }

    /* Unmount an SD card from the FAT filesystem and release resources acquired */
    esp_err_t ret_val = esp_vfs_fat_sdcard_unmount(mount_point, card);
    card = NULL;
    return ret_val;
}
