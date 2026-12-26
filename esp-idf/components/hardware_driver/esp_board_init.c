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
#include <stdint.h>
#include <stdio.h>
#include <unistd.h>
#include "bsp_board.h"
#include "esp_err.h"
#include "esp_vfs_fat.h"
#include "sdmmc_cmd.h"
#include "esp_board_init.h"

esp_err_t esp_board_init(uint32_t sample_rate, int channel_format, int bits_per_chan)
{
    printf("------------esp_board_init------------\n");
    esp_err_t ret = bsp_board_init(sample_rate, channel_format, bits_per_chan);
    if (ret != ESP_OK)
    {
        printf("esp_board_init failed: %s\n", esp_err_to_name(ret));
    }
    return ret;
}

esp_err_t esp_board_deinit(void)
{
    return bsp_board_deinit();
}

esp_err_t esp_sdcard_init(char *mount_point, size_t max_files)
{
    return bsp_sdcard_init(mount_point, max_files);
}

esp_err_t esp_sdcard_deinit(char *mount_point)
{
    return bsp_sdcard_deinit(mount_point);
}

esp_err_t esp_get_feed_data(bool is_get_raw_channel, int16_t *buffer, int buffer_len)
{
    return bsp_get_feed_data(is_get_raw_channel, buffer, buffer_len);
}

int esp_get_feed_channel(void)
{
    return bsp_get_feed_channel();
}

char *esp_get_input_format(void)
{
    return bsp_get_input_format();
}

esp_err_t esp_audio_play(const int16_t *data, int length, TickType_t ticks_to_wait)
{
    return bsp_audio_play(data, length, ticks_to_wait);
}

esp_err_t FatfsComboWrite(const void *buffer, int size, int count, FILE *stream)
{
    if (buffer == NULL || stream == NULL || size <= 0 || count <= 0)
    {
        return ESP_ERR_INVALID_ARG;
    }

    size_t written = fwrite(buffer, (size_t)size, (size_t)count, stream);
    if (written != (size_t)count)
    {
        return ESP_FAIL;
    }
    if (fflush(stream) != 0)
    {
        return ESP_FAIL;
    }
    if (fsync(fileno(stream)) != 0)
    {
        return ESP_FAIL;
    }
    return ESP_OK;
}
