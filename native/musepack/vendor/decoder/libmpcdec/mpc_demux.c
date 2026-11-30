/*
  Copyright (c) 2005-2009, The Musepack Development Team
  All rights reserved.

  Redistribution and use in source and binary forms, with or without
  modification, are permitted provided that the following conditions are
  met:

  * Redistributions of source code must retain the above copyright
  notice, this list of conditions and the following disclaimer.

  * Redistributions in binary form must reproduce the above
  copyright notice, this list of conditions and the following
  disclaimer in the documentation and/or other materials provided
  with the distribution.

  * Neither the name of the The Musepack Development Team nor the
  names of its contributors may be used to endorse or promote
  products derived from this software without specific prior
  written permission.

  THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
  "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
  LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
  A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
  OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
  SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
  LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
  DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
  THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
  (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
  OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
*/

#include <math.h>
#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <mpc/streaminfo.h>
#include <mpc/mpcdec.h>
#include <mpc/minimax.h>
#include "internal.h"
#include "decoder.h"
#include "huffman.h"
#include "mpc_bits_reader.h"

/// maximum number of seek points in the table. The distance between points will
/// be adapted so this value is never exceeded.
#define MAX_SEEK_TABLE_SIZE	65536

// streaminfo.c
mpc_status streaminfo_read_header_sv8(mpc_streaminfo* si,
									  const mpc_bits_reader * r_in,
									  mpc_size_t block_size);
mpc_status streaminfo_read_header_sv7(mpc_streaminfo* si, mpc_bits_reader * r_in);
void  streaminfo_encoder_info(mpc_streaminfo* si, const mpc_bits_reader * r_in);
void  streaminfo_gain(mpc_streaminfo* si, const mpc_bits_reader * r_in);

// mpc_decoder.c
void mpc_decoder_reset_scf(mpc_decoder * d, int value);

enum {
	MPC_BUFFER_SWAP = 1,
	MPC_BUFFER_FULL = 2,
};

static void mpc_demux_clear_buff(mpc_demux * d)
{
	d->bytes_total = 0;
	d->bits_reader.buff = d->buffer;
	d->bits_reader.count = 8;
	d->block_bits = 0;
	d->block_frames = 0;
}

// Returns the amount of unread bytes in the demux buffer.
// Unchecked version - may return a negative value when we've been reading
// past the end of the valid data as a result of some problem with the file.
static mpc_int32_t mpc_unread_bytes_unchecked(mpc_demux * d) {
	return d->bytes_total + d->buffer - d->bits_reader.buff - ((8 - d->bits_reader.count) >> 3);
}

// Returns the amount of unread bytes in the demux buffer.
static mpc_uint32_t mpc_unread_bytes(mpc_demux * d) {
	mpc_int32_t unread_bytes = mpc_unread_bytes_unchecked(d);

	if (unread_bytes < 0) return 0;
	
	return (mpc_uint32_t) unread_bytes;
}



// Returns the number of bytes available in the buffer.
static mpc_uint32_t
mpc_demux_fill(mpc_demux * d, mpc_uint32_t min_bytes, int flags)
{
	mpc_uint32_t unread_bytes = (mpc_uint32_t) mpc_unread_bytes_unchecked(d);
	int offset = 0;

	if ((mpc_int32_t)
		unread_bytes < 0) return 0; // Error - we've been reading past the end of the buffer - abort

	if (min_bytes == 0 || min_bytes > DEMUX_BUFFER_SIZE ||
		    (unread_bytes < min_bytes && (flags & MPC_BUFFER_FULL) != 0 ))
		min_bytes = DEMUX_BUFFER_SIZE;

	if (unread_bytes < min_bytes) {
		mpc_uint32_t bytes2read = min_bytes - unread_bytes;
		mpc_uint32_t bytes_free = DEMUX_BUFFER_SIZE - d->bytes_total;
		mpc_int32_t read_result;
		mpc_uint32_t bytesread;

		if (flags & MPC_BUFFER_SWAP) {
			bytes2read &= ~3u;
			offset = (unread_bytes + 3) & ~3u;
			offset -= unread_bytes;
		}

		if (bytes2read > bytes_free) {
			if (d->bits_reader.count == 0) {
				d->bits_reader.count = 8;
				d->bits_reader.buff++;
			}
			memmove(d->buffer + offset, d->bits_reader.buff, unread_bytes);
			d->bits_reader.buff = d->buffer + offset;
			d->bytes_total = unread_bytes + offset;
		}
		read_result = d->r->read(d->r, d->buffer + d->bytes_total, bytes2read);
		if (read_result < 0 || (mpc_uint32_t) read_result > bytes2read) {
			d->reader_fault = 1;
			return 0;
		}
		bytesread = (mpc_uint32_t) read_result;
		/* SV7 byte swapping is word based. A partial source word cannot be
		 * distinguished from synthetic padding by the original bit reader. */
		if ((flags & MPC_BUFFER_SWAP) && (bytesread & 3u)) {
			d->reader_fault = 1;
			return 0;
		}
		if (bytesread < bytes2read) {
			memset(d->buffer + d->bytes_total + bytesread, 0, bytes2read - bytesread); // FIXME : why ?
		}
		if (flags & MPC_BUFFER_SWAP) {
			unsigned int i, * tmp = (unsigned int *) (d->buffer + d->bytes_total);
			for(i = 0 ;i < (bytes2read >> 2); i++)
				tmp[i] = mpc_swap32(tmp[i]);
		}
		d->bytes_total += bytesread;
		unread_bytes += bytesread;
	}

	return unread_bytes;
}

static mpc_status checked_sv8_byte(mpc_demux *d, unsigned int *value)
{
	if (d->bits_reader.count == 0) {
		d->bits_reader.buff++;
		d->bits_reader.count = 8;
	}
	if (d->bits_reader.count != 8 || mpc_demux_fill(d, 1, 0) < 1)
		return MPC_STATUS_FAIL;
	*value = *d->bits_reader.buff;
	d->bits_reader.count = 0;
	return MPC_STATUS_OK;
}

/* Parse an SV8 block header using only real source bytes. The upstream bit
 * reader permits padded lookahead, which cannot establish a valid ending. */
static mpc_status checked_sv8_block(mpc_demux *d, mpc_block *block, int *header_bytes)
{
	unsigned int value;
	MPC_AUTO_FAIL(checked_sv8_byte(d, &value));
	block->key[0] = (char) value;
	MPC_AUTO_FAIL(checked_sv8_byte(d, &value));
	block->key[1] = (char) value;
	mpc_uint64_t size = 0;
	unsigned int bytes = 2;
	for (unsigned int index = 0; index < 9; ++index) {
		MPC_AUTO_FAIL(checked_sv8_byte(d, &value));
		if (size > (UINT64_MAX >> 7)) return MPC_STATUS_FAIL;
		size = (size << 7) | (value & 0x7f);
		++bytes;
		if (!(value & 0x80)) {
			if (size < bytes) return MPC_STATUS_FAIL;
			block->size = size - bytes;
			*header_bytes = (int) bytes;
			return MPC_STATUS_OK;
		}
	}
	return MPC_STATUS_FAIL;
}

static mpc_status checked_sv8_stream_header(mpc_demux *d, mpc_uint64_t length)
{
	if (length < 9 || length > mpc_unread_bytes(d)) return MPC_STATUS_FAIL;
	const unsigned char *start = d->bits_reader.buff + (d->bits_reader.count == 0);
	size_t at = 4; /* CRC */
	if (start[at++] != 8) return MPC_STATUS_FAIL;
	mpc_uint64_t values[2] = {0, 0};
	for (unsigned int field = 0; field < 2; ++field) {
		int complete = 0;
		for (unsigned int count = 0; count < 9 && at < length; ++count) {
			unsigned int byte = start[at++];
			if (values[field] > (UINT64_MAX >> 7)) return MPC_STATUS_FAIL;
			values[field] = (values[field] << 7) | (byte & 0x7f);
			if (!(byte & 0x80)) { complete = 1; break; }
		}
		if (!complete) return MPC_STATUS_FAIL;
	}
	if (length - at < 2 || values[0] == 0 || values[1] >= values[0] ||
	    values[0] > INT64_MAX - MPC_DECODER_SYNTH_DELAY - (MPC_FRAME_LENGTH - 1) ||
	    values[1] > UINT32_MAX - MPC_DECODER_SYNTH_DELAY) return MPC_STATUS_FAIL;
	return MPC_STATUS_OK;
}

/**
 * seek to a bit position in the stream
 * @param d demuxer context
 * @param fpos position in the stream in bits from the beginning of mpc datas
 * @param min_bytes number of bytes to load after seeking
 */
static mpc_status
mpc_demux_seek(mpc_demux * d, mpc_seek_t fpos, mpc_uint32_t min_bytes) {
	mpc_seek_t start_pos, end_pos;
	mpc_int_t bit_offset;

	// Validate signed source positions before converting to bit offsets.
	mpc_int64_t position = d->r->tell(d->r);
	if (position < 0 || (mpc_uint64_t) position > UINT64_MAX / 8 ||
	    (mpc_uint64_t) position < d->bytes_total) {
		d->reader_fault = 1;
		return MPC_STATUS_FAIL;
	}
	end_pos = ((mpc_seek_t) position) * 8;
	start_pos = end_pos - (mpc_seek_t) d->bytes_total * 8;

	if (fpos >= start_pos && fpos < end_pos) {
		d->bits_reader.buff = d->buffer + ((fpos - start_pos) >> 3);
		bit_offset = fpos & 7;
		d->block_bits = 0;
		d->block_frames = 0;
	} else {
		mpc_seek_t next_pos = fpos >> 3;
		if (d->si.stream_version == 7 && next_pos < (mpc_seek_t) d->si.header_position)
			return MPC_STATUS_FAIL;
		if (d->si.stream_version == 7)
			next_pos = ((next_pos - d->si.header_position) & ~(mpc_seek_t)3) + d->si.header_position;
		bit_offset = (int) (fpos - (next_pos << 3));

		mpc_demux_clear_buff(d);
		if (next_pos > INT64_MAX || !d->r->seek(d->r, (mpc_int64_t) next_pos))
			return MPC_STATUS_FAIL;
	}

	if (d->si.stream_version == 7)
		mpc_demux_fill(d, (min_bytes + ((bit_offset + 7) >> 3) + 3) & (~3), MPC_BUFFER_SWAP);
	else
		mpc_demux_fill(d, min_bytes + ((bit_offset + 7) >> 3), 0);
	d->bits_reader.buff += bit_offset >> 3;
	d->bits_reader.count = 8 - (bit_offset & 7);

	return MPC_STATUS_OK;
}

/**
 * return the current position in the stream (in bits) from the beginning
 * of the file
 * @param d demuxer context
 * @return current stream position in bits
 */
mpc_seek_t mpc_demux_pos(mpc_demux * d)
{
	mpc_int64_t position = d->r->tell(d->r);
	ptrdiff_t offset = d->bits_reader.buff - d->buffer;
	if (position < 0 || (mpc_uint64_t) position > (UINT64_MAX - 8) / 8 ||
	    (mpc_uint64_t) position < d->bytes_total || offset < 0 ||
	    (mpc_uint64_t) offset > d->bytes_total || d->bits_reader.count > 8) {
		d->reader_fault = 1;
		return UINT64_MAX;
	}
	return ((mpc_seek_t) position - d->bytes_total + (mpc_seek_t) offset) * 8 +
	       8 - d->bits_reader.count;
}

/**
 * Searches for a ID3v2-tag and reads the length (in bytes) of it.
 *
 * @param d demuxer context
 * @return size of tag, in bytes
 * @return MPC_STATUS_FAIL on errors of any kind
 */
static mpc_int32_t mpc_demux_skip_id3v2(mpc_demux * d)
{
	mpc_uint8_t  tmp [4];
	mpc_bool_t footerPresent;     // ID3v2.4-flag
	mpc_int32_t size;

    // we must be at the beginning of the stream
	if (mpc_demux_fill(d, 3, 0) < 3)
		return MPC_STATUS_FAIL;

    // check id3-tag
	if ( 0 != memcmp( d->bits_reader.buff, "ID3", 3 ) )
		return 0;

	if (mpc_demux_fill(d, 10, 0) < 10)
		return MPC_STATUS_FAIL;

	mpc_bits_read(&d->bits_reader, 24); // read ID3
	mpc_bits_read(&d->bits_reader, 16); // read tag version

	tmp[0] = mpc_bits_read(&d->bits_reader, 8); // read flags
	footerPresent = tmp[0] & 0x10;
	if ( tmp[0] & 0x0F )
		return MPC_STATUS_FAIL; // not (yet???) allowed

	tmp[0] = mpc_bits_read(&d->bits_reader, 8); // read size
	tmp[1] = mpc_bits_read(&d->bits_reader, 8); // read size
	tmp[2] = mpc_bits_read(&d->bits_reader, 8); // read size
	tmp[3] = mpc_bits_read(&d->bits_reader, 8); // read size

	if ( (tmp[0] | tmp[1] | tmp[2] | tmp[3]) & 0x80 )
		return MPC_STATUS_FAIL; // not allowed

    // read headerSize (syncsave: 4 * $0xxxxxxx = 28 significant bits)
	size = tmp[0] << 21;
	size |= tmp[1] << 14;
	size |= tmp[2] << 7;
	size |= tmp[3];

	size += 10; //header

	if ( footerPresent ) size += 10;

	/* The size field has already been consumed. Skip using this same reader so
	 * sequential sources never require a second owner or backward seek. */
	mpc_int32_t remaining = size - 10;
	while (remaining > 0) {
		mpc_uint32_t available = mpc_unread_bytes(d);
		if (available == 0) {
			available = mpc_demux_fill(d, 1, 0);
			if (available == 0)
				return MPC_STATUS_FAIL;
		}
		mpc_uint32_t count = available < (mpc_uint32_t) remaining ? available : (mpc_uint32_t) remaining;
		d->bits_reader.buff += count;
		remaining -= (mpc_int32_t) count;
	}

	return size;
}

static mpc_status mpc_demux_seek_init(mpc_demux * d)
{
	size_t seek_table_size;
	if (d->seek_table != 0)
		return MPC_STATUS_OK;

	d->seek_pwr = 6;
	if (d->si.block_pwr > d->seek_pwr)
		d->seek_pwr = d->si.block_pwr;
	seek_table_size = (2 + d->si.samples / ((mpc_uint64_t) MPC_FRAME_LENGTH << d->seek_pwr));
	while (seek_table_size > MAX_SEEK_TABLE_SIZE) {
        if (d->seek_pwr >= 52) return MPC_STATUS_FAIL;
		d->seek_pwr++;
		seek_table_size = (2 + d->si.samples / ((mpc_uint64_t) MPC_FRAME_LENGTH << d->seek_pwr));
	}
	d->seek_table = malloc((size_t)(seek_table_size * sizeof(mpc_seek_t)));
	if (d->seek_table == 0)
		return MPC_STATUS_FAIL;
	d->seek_table_capacity = (mpc_uint32_t) seek_table_size;
	d->seek_table[0] = (mpc_seek_t)mpc_demux_pos(d);
	if (d->reader_fault) return MPC_STATUS_FAIL;
	d->seek_table_size = 1;

	return MPC_STATUS_OK;
}

static mpc_status mpc_demux_ST(mpc_demux * d)
{
	mpc_uint64_t tmp;
	mpc_seek_t * table, last[2];
	mpc_bits_reader r = d->bits_reader;
	mpc_uint_t i, diff_pwr = 0, mask;
	mpc_uint32_t file_table_size;

	if (d->seek_table != 0)
		return MPC_STATUS_OK;

	mpc_bits_get_size(&r, &tmp);
	if (tmp > UINT32_MAX) return MPC_STATUS_FAIL;
	file_table_size = (mpc_uint32_t) tmp;
    if (file_table_size == 0) return MPC_STATUS_FAIL;
	d->seek_pwr = d->si.block_pwr + mpc_bits_read(&r, 4);

	tmp = 2 + d->si.samples / ((mpc_uint64_t) MPC_FRAME_LENGTH << d->seek_pwr);
	while (tmp > MAX_SEEK_TABLE_SIZE) {
        if (d->seek_pwr >= 52) return MPC_STATUS_FAIL;
		d->seek_pwr++;
		diff_pwr++;
		tmp = 2 + d->si.samples / ((mpc_uint64_t) MPC_FRAME_LENGTH << d->seek_pwr);
	}
	if (diff_pwr >= 32 || tmp > MAX_SEEK_TABLE_SIZE) return MPC_STATUS_FAIL;
	if ((file_table_size >> diff_pwr) > tmp) {
		if (tmp > (UINT32_MAX >> diff_pwr)) return MPC_STATUS_FAIL;
		file_table_size = (mpc_uint32_t) (tmp << diff_pwr);
	}
	d->seek_table = malloc((size_t) (tmp * sizeof(mpc_seek_t)));
	if (!d->seek_table) return MPC_STATUS_FAIL;
	d->seek_table_capacity = (mpc_uint32_t) tmp;
	d->seek_table_size = (file_table_size + ((1u << diff_pwr) - 1)) >> diff_pwr;

	table = d->seek_table;
	mpc_bits_get_size(&r, &tmp);
	table[0] = last[0] = (mpc_seek_t) (tmp + d->si.header_position) * 8;

	if (d->seek_table_size == 1)
		return MPC_STATUS_OK;

	mpc_bits_get_size(&r, &tmp);
	last[1] = (mpc_seek_t) (tmp + d->si.header_position) * 8;
	if (diff_pwr == 0) table[1] = last[1];

	mask = (1u << diff_pwr) - 1;
	for (i = 2; i < file_table_size; i++) {
		int code = mpc_bits_golomb_dec(&r, 12);
		if (code & 1)
			code = -(code & (-1 << 1));
		code <<= 2;
		last[i & 1] = code + 2 * last[(i-1) & 1] - last[i & 1];
		if ((i & mask) == 0)
			table[i >> diff_pwr] = last[i & 1];
	}
	return MPC_STATUS_OK;
}

static mpc_status mpc_demux_SP(mpc_demux * d, int size, int block_size)
{
	mpc_seek_t cur;
	mpc_uint64_t ptr;
	mpc_block b;
	int st_head_size;

	cur = mpc_demux_pos(d);
	mpc_bits_get_size(&d->bits_reader, &ptr);
	MPC_AUTO_FAIL( mpc_demux_seek(d, (ptr - size) * 8 + cur, 11) );
	st_head_size = mpc_bits_get_block(&d->bits_reader, &b);
	if (memcmp(b.key, "ST", 2) == 0) {
		d->chap_pos = (ptr - size + b.size + st_head_size) * 8 + cur;
		d->chap_nb = -1;
		if (mpc_demux_fill(d, (mpc_uint32_t) b.size, 0) < b.size)
			return MPC_STATUS_FAIL;
		MPC_AUTO_FAIL( mpc_demux_ST(d) );
	}
	return mpc_demux_seek(d, cur, 11 + block_size);
}

static void mpc_demux_chap_empty(mpc_demux * d) {
	free(d->chap); d->chap = 0;
	d->chap_nb = 0; // -1 for undefined, 0 for no chapters
	d->chap_pos = 0;
}

static mpc_status mpc_demux_chap_find_inner(mpc_demux * d)
{
	mpc_block b;
	int tag_size = 0, chap_size = 0, size, i = 0;

	d->chap_nb = 0;

	if (d->si.stream_version < 8)
		return MPC_STATUS_OK;

	if (d->chap_pos == 0) {
		mpc_uint64_t cur_pos = (d->si.header_position + 4) * 8;
		MPC_AUTO_FAIL( mpc_demux_seek(d, cur_pos, 11) ); // seek to the beginning of the stream
		size = mpc_bits_get_block(&d->bits_reader, &b);
		while (memcmp(b.key, "SE", 2) != 0) {
			mpc_uint64_t new_pos = cur_pos + (size + b.size) * 8;
			MPC_AUTO_FAIL(mpc_check_key(b.key));

			if (memcmp(b.key, "CT", 2) == 0) {
				if (d->chap_pos == 0) d->chap_pos = cur_pos;
			} else {
				d->chap_pos = 0;
			}
			if (new_pos <= cur_pos)
				return MPC_STATUS_FAIL;
			cur_pos = new_pos;
			
			MPC_AUTO_FAIL( mpc_demux_seek(d, cur_pos, 11) );
			size = mpc_bits_get_block(&d->bits_reader, &b);
		}
		if (d->chap_pos == 0)
			d->chap_pos = cur_pos;
	}

	mpc_demux_seek(d, d->chap_pos, 20);
	size = mpc_bits_get_block(&d->bits_reader, &b);
	while (memcmp(b.key, "CT", 2) == 0) {
		mpc_uint64_t chap_sample;
		d->chap_nb++;
		chap_size += size;
		size = mpc_bits_get_size(&d->bits_reader, &chap_sample) + 4;
		chap_size += size;
		tag_size += b.size - size;
		MPC_AUTO_FAIL( mpc_demux_seek(d, d->chap_pos + (chap_size + tag_size) * 8, 20) );
		size = mpc_bits_get_block(&d->bits_reader, &b);
	}

	if (d->chap_nb > 0) {
		char * ptag;
		d->chap = malloc(sizeof(mpc_chap_info) * d->chap_nb + tag_size);
		if (d->chap == 0)
			return MPC_STATUS_FAIL;

		ptag = (char*)(d->chap + d->chap_nb);

		MPC_AUTO_FAIL( mpc_demux_seek(d, d->chap_pos, 11) );
		size = mpc_bits_get_block(&d->bits_reader, &b);
		while (memcmp(b.key, "CT", 2) == 0) {
			mpc_uint_t tmp_size;
			char * tmp_ptag = ptag;
			if (mpc_demux_fill(d, 11 + (mpc_uint32_t) b.size, 0) < b.size)
				return MPC_STATUS_FAIL;
			size = mpc_bits_get_size(&d->bits_reader, &d->chap[i].sample) + 4;
			d->chap[i].gain = (mpc_uint16_t) mpc_bits_read(&d->bits_reader, 16);
			d->chap[i].peak = (mpc_uint16_t) mpc_bits_read(&d->bits_reader, 16);

			tmp_size = b.size - size;
			do {
				mpc_uint_t rd_size = tmp_size;
				mpc_uint8_t * tmp_buff = d->bits_reader.buff + ((8 - d->bits_reader.count) >> 3);
				mpc_uint32_t avail_bytes = d->bytes_total + d->buffer - tmp_buff;
				rd_size = mini(rd_size, avail_bytes);
				memcpy(tmp_ptag, tmp_buff, rd_size);
				tmp_size -= rd_size;
				tmp_ptag += rd_size;
				d->bits_reader.buff += rd_size;
				mpc_demux_fill(d, tmp_size, 0);
			} while (tmp_size > 0);

			d->chap[i].tag_size = b.size - size;
			d->chap[i].tag = ptag;
			ptag += b.size - size;
			i++;
			size = mpc_bits_get_block(&d->bits_reader, &b);
		}
	}

	d->bits_reader.buff -= size;
	return MPC_STATUS_OK;
}

static mpc_status mpc_demux_chap_find(mpc_demux * d) {
	mpc_status s = mpc_demux_chap_find_inner(d);
	if (MPC_IS_FAILURE(s))
		mpc_demux_chap_empty(d);
	return s;
}

/**
 * Gets the number of chapters in the stream
 * @param d pointer to a musepack demuxer
 * @return the number of chapters found in the stream
 */
mpc_int_t mpc_demux_chap_nb(mpc_demux * d)
{
	if (d->chap_nb == -1)
		mpc_demux_chap_find(d);
	return d->chap_nb;
}

/**
 * Gets datas associated to a given chapter
 * The chapter tag is an APEv2 tag without the preamble
 * @param d pointer to a musepack demuxer
 * @param chap_nb chapter number you want datas (from 0 to mpc_demux_chap_nb(d) - 1)
 * @return the chapter information structure
 */
mpc_chap_info const * mpc_demux_chap(mpc_demux * d, int chap_nb)
{
	if (d->chap_nb == -1)
		mpc_demux_chap_find(d);
	if (chap_nb >= d->chap_nb || chap_nb < 0)
		return 0;
	return &d->chap[chap_nb];
}

static mpc_status mpc_demux_header(mpc_demux * d)
{
	char magic[4];

	d->si.pns = 0xFF;
	d->si.profile_name = "n.a.";

    // get header position
	d->si.header_position = mpc_demux_skip_id3v2(d);
	if(d->si.header_position < 0)
		return MPC_STATUS_FAIL;

	d->si.tag_offset = d->si.total_file_length = d->r->get_size(d->r);

	if (mpc_demux_fill(d, 4, 0) < 4) return MPC_STATUS_FAIL;
	magic[0] = mpc_bits_read(&d->bits_reader, 8);
	magic[1] = mpc_bits_read(&d->bits_reader, 8);
	magic[2] = mpc_bits_read(&d->bits_reader, 8);
	magic[3] = mpc_bits_read(&d->bits_reader, 8);

	if (memcmp(magic, "MP+", 3) == 0) {
		d->si.stream_version = magic[3] & 15;
		d->si.pns = magic[3] >> 4;
		if (d->si.stream_version != 7)
			return MPC_STATUS_FAIL;
		if (mpc_demux_fill(d, 6 * 4, MPC_BUFFER_SWAP) < 6 * 4) // header block size + endian convertion
			return MPC_STATUS_FAIL;
		MPC_AUTO_FAIL( streaminfo_read_header_sv7(&d->si, &d->bits_reader) );
	} else if (memcmp(magic, "MPCK", 4) == 0) {
		mpc_block b;
		int size;
		MPC_AUTO_FAIL(checked_sv8_block(d, &b, &size));
		while( memcmp(b.key, "AP", 2) != 0 ){ // scan all blocks until audio
			if (mpc_check_key(b.key) != MPC_STATUS_OK)
				return MPC_STATUS_FAIL;
			if (b.size > (mpc_uint64_t) DEMUX_BUFFER_SIZE - 11)
				return MPC_STATUS_FAIL;
			
			if (mpc_demux_fill(d, (mpc_uint32_t) b.size, 0) < b.size)
				return MPC_STATUS_FAIL;

			if (memcmp(b.key, "SH", 2) == 0) {
				MPC_AUTO_FAIL(checked_sv8_stream_header(d, b.size));
				MPC_AUTO_FAIL( streaminfo_read_header_sv8(&d->si, &d->bits_reader, (mpc_uint32_t) b.size) );
			} else if (memcmp(b.key, "RG", 2) == 0) {
				streaminfo_gain(&d->si, &d->bits_reader);
			} else if (memcmp(b.key, "EI", 2) == 0) {
				streaminfo_encoder_info(&d->si, &d->bits_reader);
			}
			d->bits_reader.buff += b.size;
			MPC_AUTO_FAIL(checked_sv8_block(d, &b, &size));
		}
		d->bits_reader.buff -= size;
		if (d->si.stream_version == 0) // si not initialized !!!
			return MPC_STATUS_FAIL;
	} else {
		return MPC_STATUS_FAIL;
	}

	return MPC_STATUS_OK;
}

mpc_demux * mpc_demux_init(mpc_reader * p_reader)
{
	mpc_demux* p_tmp = malloc(sizeof(mpc_demux));

	if (p_tmp != 0) {
		memset(p_tmp, 0, sizeof(mpc_demux));
		p_tmp->r = p_reader;
		p_tmp->chap_nb = -1;
		mpc_demux_clear_buff(p_tmp);
		if (mpc_demux_header(p_tmp) == MPC_STATUS_OK &&
				  mpc_demux_seek_init(p_tmp) == MPC_STATUS_OK) {
			p_tmp->d = mpc_decoder_init(&p_tmp->si);
            if (!p_tmp->d) {
                free(p_tmp->seek_table);
                free(p_tmp);
                p_tmp = 0;
            }
		} else {
			if (p_tmp->seek_table)
				free(p_tmp->seek_table);
			free(p_tmp);
			p_tmp = 0;
		}
	}

	return p_tmp;
}

void mpc_demux_exit(mpc_demux * d)
{
	mpc_decoder_exit(d->d);
	free(d->seek_table);
	free(d->chap);
	free(d);
}

void mpc_demux_get_info(mpc_demux * d, mpc_streaminfo * i)
{
	memcpy(i, &d->si, sizeof d->si);
}

static mpc_status append_seek_point(mpc_demux *d, mpc_seek_t adjustment)
{
	if (!d->r->canseek(d->r)) return MPC_STATUS_OK;
	if (!d->seek_table || d->seek_pwr > 52) return MPC_STATUS_FAIL;
	mpc_uint64_t sample = d->d->decoded_samples;
	if (sample % MPC_FRAME_LENGTH != 0) return MPC_STATUS_OK;
	mpc_uint64_t frames = sample / MPC_FRAME_LENGTH;
	if ((frames & (((mpc_uint64_t) 1 << d->seek_pwr) - 1)) != 0 ||
	    (frames >> d->seek_pwr) != d->seek_table_size) return MPC_STATUS_OK;
	if (d->seek_table_size >= d->seek_table_capacity) return MPC_STATUS_FAIL;
	mpc_seek_t position = mpc_demux_pos(d);
	if (d->reader_fault || position < adjustment) return MPC_STATUS_FAIL;
	d->seek_table[d->seek_table_size++] = position - adjustment;
	return MPC_STATUS_OK;
}

static mpc_status mpc_demux_decode_inner(mpc_demux * d, mpc_frame_info * i)
{
	mpc_bits_reader r;
	if (d->si.stream_version >= 8) {
		i->is_key_frame = MPC_FALSE;

		if (d->block_frames == 0) {
			mpc_block b = {{0,0},0};
			d->bits_reader.count &= -8;
			MPC_AUTO_FAIL(append_seek_point(d, 0));
			int header_bytes;
			MPC_AUTO_FAIL(checked_sv8_block(d, &b, &header_bytes));
			while( memcmp(b.key, "AP", 2) != 0 ) { // scan all blocks until audio
				MPC_AUTO_FAIL( mpc_check_key(b.key) );

				if (memcmp(b.key, "SE", 2) == 0) { // end block
					if (b.size != 0) return MPC_STATUS_FAIL;
					i->bits = -1;
					return MPC_STATUS_OK;
				}

				if (b.size > DEMUX_BUFFER_SIZE - 11 ||
				    mpc_demux_fill(d, (mpc_uint32_t) b.size, MPC_BUFFER_FULL) < b.size)
					return MPC_STATUS_FAIL;

				d->bits_reader.buff += b.size;
				MPC_AUTO_FAIL(checked_sv8_block(d, &b, &header_bytes));
			}
			if (b.size > DEMUX_BUFFER_SIZE - 11 ||
			    mpc_demux_fill(d, (mpc_uint32_t) b.size, MPC_BUFFER_FULL) < b.size)
				return MPC_STATUS_FAIL;
			if (b.size == 0) return MPC_STATUS_FAIL;
			d->block_bits = (mpc_uint32_t) b.size * 8;
			d->block_frames = 1 << d->si.block_pwr;
			if (d->sv8_audio_blocks == UINT64_MAX) return MPC_STATUS_FAIL;
			++d->sv8_audio_blocks;
			i->is_key_frame = MPC_TRUE;
		}
		if (d->buffer + d->bytes_total - d->bits_reader.buff <= MAX_FRAME_SIZE)
			mpc_demux_fill(d, (d->block_bits >> 3) + 1, MPC_BUFFER_FULL);
		r = d->bits_reader;
		mpc_decoder_decode_frame(d->d, &d->bits_reader, i);
		if (d->d->sv7_invalid_final_count) return MPC_STATUS_FAIL;
		d->block_bits -= ((d->bits_reader.buff - r.buff) << 3) + r.count - d->bits_reader.count;
		d->block_frames--;
		if (d->block_bits < 0 || (d->block_frames == 0 && d->block_bits > 7))
			return MPC_STATUS_FAIL;
	} else {
		MPC_AUTO_FAIL(append_seek_point(d, 0));
		mpc_demux_fill(d, MAX_FRAME_SIZE, MPC_BUFFER_FULL | MPC_BUFFER_SWAP);
		d->block_bits = (mpc_int_t) mpc_bits_read(&d->bits_reader, 20); // read frame size
		if (MPC_FRAME_LENGTH > d->d->samples - d->d->decoded_samples - 1) d->block_bits += 11; // we will read last frame size
		r = d->bits_reader;
		mpc_decoder_decode_frame(d->d, &d->bits_reader, i);
		if (d->d->sv7_invalid_final_count) return MPC_STATUS_FAIL;
		if (i->bits != -1 && d->block_bits != ((d->bits_reader.buff - r.buff) << 3) + r.count - d->bits_reader.count)
			return MPC_STATUS_FAIL;
	}
	if (i->bits != -1 && d->buffer + d->bytes_total < d->bits_reader.buff + ((8 - d->bits_reader.count) >> 3))
		return MPC_STATUS_FAIL;

	return MPC_STATUS_OK;
}

mpc_status mpc_demux_decode(mpc_demux * d, mpc_frame_info * i) {
	mpc_status s = mpc_demux_decode_inner(d, i);
	if (d->reader_fault) s = MPC_STATUS_FAIL;
	if (MPC_IS_FAILURE(s))
		i->bits = -1; // we pretend it's end of file
	return s;
}

mpc_status mpc_demux_confirm_sv8_end(mpc_demux *d, int (*cancelled)(void *), void *context)
{
	if (!d || !d->d || d->si.stream_version != 8 || d->reader_fault ||
	    d->sv8_audio_blocks == 0 || d->block_bits < 0 ||
	    d->si.samples > UINT64_MAX - MPC_DECODER_SYNTH_DELAY - (MPC_FRAME_LENGTH - 1))
		return MPC_STATUS_FAIL;
	/* The final AP may contain fewer frames than its nominal block capacity.
	 * The reference encoder writes ceil((samples + synthesis delay) / Q)
	 * coded frames and aligns that final block to one byte. */
	mpc_uint64_t expected_frames = (d->si.samples + MPC_DECODER_SYNTH_DELAY + MPC_FRAME_LENGTH - 1) / MPC_FRAME_LENGTH;
	if (d->d->decoded_samples % MPC_FRAME_LENGTH != 0 ||
	    d->d->decoded_samples / MPC_FRAME_LENGTH != expected_frames)
		return MPC_STATUS_FAIL;
	/* Edited SV8 can retain full coded frames after its declared interval.
	 * Decode those frames without publishing them, so residual coded bits
	 * cannot be mistaken for byte-alignment padding. */
	while (d->block_bits > 7) {
		if (cancelled && cancelled(context)) return MPC_STATUS_FAIL;
		if (d->block_frames == 0 || d->d->decoded_samples > UINT64_MAX - MPC_FRAME_LENGTH)
			return MPC_STATUS_FAIL;
		float scratch[MPC_DECODER_BUFFER_LENGTH];
		mpc_frame_info frame = {0};
		frame.buffer = scratch;
		mpc_bits_reader before = d->bits_reader;
		mpc_uint64_t saved_samples = d->d->samples;
		d->d->samples = d->d->decoded_samples + MPC_FRAME_LENGTH;
		mpc_decoder_decode_frame(d->d, &d->bits_reader, &frame);
		d->d->samples = saved_samples;
		ptrdiff_t bytes = d->bits_reader.buff - before.buff;
		if (bytes < 0 || bytes > INT32_MAX / 8) return MPC_STATUS_FAIL;
		int64_t consumed = (int64_t) bytes * 8 + before.count - d->bits_reader.count;
		if (frame.bits <= 0 || consumed <= 0 || consumed != frame.bits || consumed > d->block_bits ||
		    d->bits_reader.buff + ((8 - d->bits_reader.count) >> 3) > d->buffer + d->bytes_total)
			return MPC_STATUS_FAIL;
		d->block_bits -= (mpc_int32_t) consumed;
		--d->block_frames;
	}
	/* The final AP was loaded in full before decoding. Consume its remaining
	 * real bits, including permitted final block padding, before reading SE. */
	while (d->block_bits > 0) {
		if (cancelled && cancelled(context)) return MPC_STATUS_FAIL;
		ptrdiff_t remaining = d->buffer + d->bytes_total - d->bits_reader.buff;
		if (remaining <= 0 || d->bits_reader.count > 8) return MPC_STATUS_FAIL;
		mpc_uint64_t available = ((mpc_uint64_t) remaining - 1) * 8 + d->bits_reader.count;
		unsigned int count = d->block_bits < 24 ? (unsigned int) d->block_bits : 24;
		if (available < count) return MPC_STATUS_FAIL;
		if (mpc_bits_read(&d->bits_reader, count) != 0) return MPC_STATUS_FAIL;
		d->block_bits -= (mpc_int32_t) count;
	}
	d->bits_reader.count &= ~7u;
	for (unsigned int blocks = 0; blocks < 256; ++blocks) {
		if (cancelled && cancelled(context)) return MPC_STATUS_FAIL;
		mpc_block block;
		int header_bytes;
		MPC_AUTO_FAIL(checked_sv8_block(d, &block, &header_bytes));
		MPC_AUTO_FAIL(mpc_check_key(block.key));
		if (memcmp(block.key, "SE", 2) == 0)
			return block.size == 0 ? MPC_STATUS_OK : MPC_STATUS_FAIL;
		/* Further audio blocks need a separate decoder/frame ledger. */
		if (memcmp(block.key, "AP", 2) == 0 || block.size > 1024 * 1024)
			return MPC_STATUS_FAIL;
		while (block.size > 0) {
			if (cancelled && cancelled(context)) return MPC_STATUS_FAIL;
			mpc_uint32_t amount = block.size > DEMUX_BUFFER_SIZE / 2
				? DEMUX_BUFFER_SIZE / 2 : (mpc_uint32_t) block.size;
			if (mpc_demux_fill(d, amount, 0) < amount) return MPC_STATUS_FAIL;
			d->bits_reader.buff += amount;
			block.size -= amount;
		}
	}
	return MPC_STATUS_FAIL;
}

int mpc_demux_confirm_sv7_end(mpc_demux *d, mpc_uint64_t *valid_samples)
{
	if (!d || !d->d || !valid_samples || d->si.stream_version != 7 || d->reader_fault)
		return -1;
	if (d->d->samples > UINT64_MAX - MPC_DECODER_SYNTH_DELAY - (MPC_FRAME_LENGTH - 1))
		return -1;
	mpc_uint64_t required = (d->d->samples + MPC_DECODER_SYNTH_DELAY + MPC_FRAME_LENGTH - 1) / MPC_FRAME_LENGTH;
	if (d->d->decoded_samples / MPC_FRAME_LENGTH < required) return 0;
	if (d->d->decoded_samples % MPC_FRAME_LENGTH != 0 ||
	    d->d->decoded_samples / MPC_FRAME_LENGTH != required || d->d->samples_to_skip != 0 ||
	    d->d->sv7_invalid_final_count || (d->si.is_true_gapless && !d->d->sv7_final_count_seen))
		return -1;
	/* This first supported ending has no trailer tags. Read the real tail and
	 * require at most the zero padding of a final aligned 32-bit word. */
	(void) mpc_demux_fill(d, DEMUX_BUFFER_SIZE, MPC_BUFFER_FULL | MPC_BUFFER_SWAP);
	if (d->reader_fault) return -1;
	ptrdiff_t remaining = d->buffer + d->bytes_total - d->bits_reader.buff;
	if (remaining < 0 || d->bits_reader.count > 8 || (remaining == 0 && d->bits_reader.count != 8)) return -1;
	mpc_uint64_t bits = remaining == 0 ? 0 : ((mpc_uint64_t) remaining - 1) * 8 + d->bits_reader.count;
	if (bits > 31) return -1;
	while (bits > 0) {
		unsigned int count = bits > 24 ? 24 : (unsigned int) bits;
		if (mpc_bits_read(&d->bits_reader, count) != 0) return -1;
		bits -= count;
	}
	*valid_samples = d->d->samples;
	return 1;
}

mpc_status mpc_demux_seek_second(mpc_demux * d, double seconds)
{
	return mpc_demux_seek_sample(d, (mpc_int64_t)(seconds * (double)d->si.sample_freq + 0.5));
}

mpc_status mpc_demux_seek_sample(mpc_demux * d, mpc_uint64_t destsample)
{
	mpc_uint32_t fwd, samples_to_skip, i;
	mpc_uint32_t block_samples = MPC_FRAME_LENGTH << d->si.block_pwr;
	mpc_seek_t fpos;

	destsample += d->si.beg_silence;
	if (destsample > d->si.samples) destsample = d->si.samples;
	fwd = (mpc_uint32_t) (destsample / block_samples);
	samples_to_skip = MPC_DECODER_SYNTH_DELAY +
			(mpc_uint32_t) (destsample % block_samples);
	if (d->si.stream_version == 7) {
		if (fwd > 32) {
			fwd -= 32;
			samples_to_skip += MPC_FRAME_LENGTH * 32;
		} else {
			samples_to_skip += MPC_FRAME_LENGTH * fwd;
			fwd = 0;
		}
	}

	i = fwd >> (d->seek_pwr - d->si.block_pwr);
	if (i >= d->seek_table_size)
		i = d->seek_table_size - 1;
	fpos = d->seek_table[i];
	i <<= d->seek_pwr - d->si.block_pwr;
	d->d->decoded_samples = i * block_samples;

	if (d->si.stream_version >= 8) {
		mpc_block b;
		int size;
		mpc_demux_seek(d, fpos, 11);
		size = mpc_bits_get_block(&d->bits_reader, &b);
		while(i < fwd) {
			if (memcmp(b.key, "AP", 2) == 0) {
				MPC_AUTO_FAIL(append_seek_point(d, (mpc_seek_t) 8 * size));
				d->d->decoded_samples += block_samples;
				i++;
			}
			fpos += ((mpc_uint32_t)b.size + size) * 8;
			mpc_demux_seek(d, fpos, 11);
			size = mpc_bits_get_block(&d->bits_reader, &b);
		}
		d->bits_reader.buff -= size;
	} else {
		mpc_decoder_reset_scf(d->d, fwd != 0);
		mpc_demux_seek(d, fpos, 4);
		for( ; i < fwd; i++){
			MPC_AUTO_FAIL(append_seek_point(d, 0));
			d->d->decoded_samples += block_samples;
			fpos += mpc_bits_read(&d->bits_reader, 20) + 20;
			mpc_demux_seek(d, fpos, 4);
		}
	}
	d->d->samples_to_skip = samples_to_skip;
	return MPC_STATUS_OK;
}

void mpc_set_replay_level(mpc_demux * d, float level, mpc_bool_t use_gain,
						  mpc_bool_t use_title, mpc_bool_t clip_prevention)
{
	float peak = (float) ( use_title ? d->si.peak_title : d->si.peak_album );
	float gain = (float) ( use_title ? d->si.gain_title : d->si.gain_album );

	if(!use_gain && !clip_prevention)
		return;

	if(!peak)
		peak = 1.;
	else
		peak = (float) ( (1 << 15) / pow(10, peak / (20 * 256)) );

	if(!gain)
		gain = 1.;
	else
		gain = (float) pow(10, (level - gain / 256) / 20);

	if(clip_prevention && (peak < gain || !use_gain))
		gain = peak;

	mpc_decoder_scale_output(d->d, gain);
}
