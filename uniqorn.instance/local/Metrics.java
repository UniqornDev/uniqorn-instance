package local;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import aeonics.data.Data;
import aeonics.manager.Config;
import aeonics.manager.Manager;
import aeonics.util.Json;
import uniqorn.Api;

/**
 * Persistence of the instance metrics as flat files, one set of files per UTC day under
 * {@code <rootstorage>/<metrics>/YYYY/MM/}.
 * <ul>
 * <li><b>Minute:</b> each completed monitor window is appended as one JSON line to {@code DD.jsonl}.</li>
 * <li><b>Hourly:</b> when the day is over, its minutes are compressed to {@code DD.jsonl.gz} and rolled up
 * into {@code DD.hourly.jsonl} (at most 24 lines).</li>
 * <li><b>Read:</b> ranges up to {@link #MINUTE_RANGE} are served per minute, longer ranges per hour.
 * A day that is not rolled up yet (today, or after a crash) is aggregated on the fly, so every day is
 * readable at both resolutions.</li>
 * </ul>
 * Every slot carries {@code _from} and {@code _to}, then {@code type / key / code / leaf}. Leaves only hold sums
 * ({@code _count}, {@code _total}) so that any coarser view stays exact. Hourly leaves add {@code _peak}, the
 * highest minute average ({@code _total / _count}) within the hour.
 */
final class Metrics
{
	/**
	 * The longest range served at minute resolution, in milliseconds
	 */
	static final long MINUTE_RANGE = 48 * 3_600_000L;
	static final long HOUR = 3_600_000L;

	private static final String RAW = ".jsonl";
	private static final String MINUTES = ".jsonl.gz";
	private static final String HOURLY = ".hourly.jsonl";
	private static final String TMP = ".tmp";

	private static BufferedWriter writer = null;
	private static LocalDate openDay = null;
	private static long lastFrom = 0;

	private Metrics() { /* no instances */ }

	/**
	 * Rolls up the days left raw before today and resumes after the last slot written today.
	 */
	static synchronized void boot() throws IOException
	{
		Path root = root();
		if( Files.isDirectory(root) )
		{
			try( Stream<Path> files = Files.walk(root) )
			{
				for( Path p : (Iterable<Path>) files::iterator )
					if( p.getFileName().toString().endsWith(TMP) ) Files.deleteIfExists(p);
			}
		}

		LocalDate today = LocalDate.now(ZoneOffset.UTC);
		rollupBefore(today);

		Path raw = file(today, RAW);
		if( Files.isRegularFile(raw) )
			forEachSlot(raw, slot -> lastFrom = Math.max(lastFrom, slot.asLong("_from")));
	}

	/**
	 * Appends one completed monitor window. A window that was already written is ignored.
	 * @param slot the window, with {@code _from} and {@code _to}
	 */
	static synchronized void write(Data slot) throws IOException
	{
		long from = slot.asLong("_from");
		if( from <= lastFrom ) return;

		LocalDate day = day(from);
		if( !day.equals(openDay) )
		{
			close();
			rollupBefore(day);
			Path raw = file(day, RAW);
			Files.createDirectories(raw.getParent());
			writer = Files.newBufferedWriter(raw, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
			openDay = day;
		}

		try
		{
			writer.write(slot.toString());
			writer.write('\n');
			writer.flush();
			lastFrom = from;
		}
		catch(IOException e)
		{
			// reopen on the next write
			close();
			throw e;
		}
	}

	/**
	 * Returns the slots overlapping the given range, ordered by time, per minute or per hour depending on the range length.
	 * @param from the start timestamp in milliseconds (inclusive)
	 * @param to the end timestamp in milliseconds (inclusive)
	 * @return the list of slots
	 */
	static synchronized Data read(long from, long to) throws IOException
	{
		boolean minutes = (to - from) <= MINUTE_RANGE;
		Data result = Data.list();
		Consumer<Data> keep = slot ->
		{
			if( slot.asLong("_to") > from && slot.asLong("_from") <= to )
				result.add(slot);
		};

		for( LocalDate d = day(from); !d.isAfter(day(to)); d = d.plusDays(1) )
		{
			Path minuteFile = minuteFile(d);
			if( minutes )
			{
				if( minuteFile != null ) forEachSlot(minuteFile, keep);
			}
			else if( Files.isRegularFile(file(d, HOURLY)) )
				forEachSlot(file(d, HOURLY), keep);
			else if( minuteFile != null )
				hourly(minuteFile).values().forEach(keep);
		}
		return result;
	}

	/**
	 * Removes all files of the days before the given date.
	 * @param until the timestamp in milliseconds (exclusive), only its UTC day is considered
	 */
	static synchronized void clear(long until) throws IOException
	{
		Path root = root();
		if( !Files.isDirectory(root) ) return;

		LocalDate cutoff = day(until);
		if( openDay != null && openDay.isBefore(cutoff) ) close();

		List<Path> all = new ArrayList<>();
		try( Stream<Path> files = Files.walk(root) ) { files.forEach(all::add); }

		// deepest first, so that emptied directories can go too
		all.sort(Comparator.reverseOrder());
		for( Path p : all )
		{
			if( p.equals(root) ) continue;
			if( Files.isDirectory(p) )
			{
				try( Stream<Path> content = Files.list(p) ) { if( content.findAny().isEmpty() ) Files.delete(p); }
			}
			else
			{
				LocalDate d = dayOf(p);
				if( d != null && d.isBefore(cutoff) ) Files.delete(p);
			}
		}
	}

	/**
	 * Writes the minute lines of each day in range as one {@code YYYY-MM-DD.jsonl} zip entry.
	 * @param from the start timestamp in milliseconds, only its UTC day is considered
	 * @param to the end timestamp in milliseconds, only its UTC day is considered
	 * @param zip the target archive
	 */
	static synchronized void download(long from, long to, ZipOutputStream zip) throws IOException
	{
		for( LocalDate d = day(from); !d.isAfter(day(to)); d = d.plusDays(1) )
		{
			Path minuteFile = minuteFile(d);
			if( minuteFile == null ) continue;

			zip.putNextEntry(new ZipEntry(d + ".jsonl"));
			try( InputStream in = open(minuteFile) ) { in.transferTo(zip); }
			zip.closeEntry();
		}
	}

	/**
	 * Compresses and rolls up every raw day before the given one.
	 */
	private static void rollupBefore(LocalDate day) throws IOException
	{
		Path root = root();
		if( !Files.isDirectory(root) ) return;

		List<Path> raws = new ArrayList<>();
		try( Stream<Path> files = Files.walk(root) )
		{
			files.filter(p -> p.getFileName().toString().endsWith(RAW) && !p.getFileName().toString().endsWith(HOURLY))
				.forEach(raws::add);
		}

		for( Path raw : raws )
		{
			LocalDate d = dayOf(raw);
			if( d == null || !d.isBefore(day) ) continue;

			Path minutes = file(d, MINUTES);
			Path hourly = file(d, HOURLY);
			Path minutesTmp = Path.of(minutes + TMP);
			Path hourlyTmp = Path.of(hourly + TMP);

			try( OutputStream out = new GZIPOutputStream(Files.newOutputStream(minutesTmp)) )
			{
				Files.copy(raw, out);
			}
			try( BufferedWriter out = Files.newBufferedWriter(hourlyTmp, StandardCharsets.UTF_8) )
			{
				for( Data slot : hourly(raw).values() )
				{
					out.write(slot.toString());
					out.write('\n');
				}
			}

			// the raw file stays until both results are in place, so an interrupted rollup is redone at boot
			Files.move(minutesTmp, minutes, StandardCopyOption.REPLACE_EXISTING);
			Files.move(hourlyTmp, hourly, StandardCopyOption.REPLACE_EXISTING);
			Files.delete(raw);
		}
	}

	/**
	 * Aggregates the minute slots of one file into hourly slots.
	 */
	private static TreeMap<Long, Data> hourly(Path minuteFile) throws IOException
	{
		TreeMap<Long, Data> hours = new TreeMap<>();
		forEachSlot(minuteFile, slot ->
		{
			long from = slot.asLong("_from");
			long hour = from - (from % HOUR);
			Data target = hours.computeIfAbsent(hour, h -> Data.map().put("_from", h).put("_to", h + HOUR));

			for( Map.Entry<String, Data> type : slot.entrySet() )
			{
				if( type.getKey().startsWith("_") || !type.getValue().isMap() ) continue;
				for( Map.Entry<String, Data> key : type.getValue().entrySet() )
				{
					if( !key.getValue().isMap() ) continue;
					for( Map.Entry<String, Data> code : key.getValue().entrySet() )
					{
						Data leaf = code.getValue();
						if( !leaf.isMap() ) continue;

						long count = leaf.asLong("_count");
						long total = leaf.asLong("_total");

						Data t = target.get(type.getKey());
						if( !t.isMap() ) { t = Data.map(); target.put(type.getKey(), t); }
						Data k = t.get(key.getKey());
						if( !k.isMap() ) { k = Data.map(); t.put(key.getKey(), k); }
						Data c = k.get(code.getKey());
						if( !c.isMap() ) { c = Data.map().put("_count", 0).put("_total", 0).put("_peak", 0); k.put(code.getKey(), c); }

						c.put("_count", c.asLong("_count") + count);
						c.put("_total", c.asLong("_total") + total);
						if( count > 0 ) c.put("_peak", Math.max(c.asLong("_peak"), total / count));
					}
				}
			}
		});
		return hours;
	}

	private static void forEachSlot(Path file, Consumer<Data> consumer) throws IOException
	{
		try( BufferedReader reader = new BufferedReader(new InputStreamReader(open(file), StandardCharsets.UTF_8)) )
		{
			String line;
			while( (line = reader.readLine()) != null )
			{
				if( line.isBlank() ) continue;
				Data slot = Json.decode(line);
				// a line cut by a crash does not decode to a complete slot
				if( slot.isMap() && slot.isNumber("_from") && slot.isNumber("_to") )
					consumer.accept(slot);
			}
		}
	}

	private static InputStream open(Path file) throws IOException
	{
		InputStream in = Files.newInputStream(file);
		return file.getFileName().toString().endsWith(".gz") ? new GZIPInputStream(in) : in;
	}

	/**
	 * The minute data of a day, raw or compressed, or null if there is none.
	 */
	private static Path minuteFile(LocalDate day)
	{
		Path raw = file(day, RAW);
		if( Files.isRegularFile(raw) ) return raw;
		Path minutes = file(day, MINUTES);
		if( Files.isRegularFile(minutes) ) return minutes;
		return null;
	}

	private static void close()
	{
		if( writer != null )
		{
			try { writer.close(); }
			catch(IOException e) { /* the file is reopened on the next write */ }
		}
		writer = null;
		openDay = null;
	}

	private static Path root()
	{
		return Path.of(Manager.of(Config.class).get(Api.class, "rootstorage").asString(),
			Manager.of(Config.class).get(Api.class, "metrics").asString());
	}

	private static Path file(LocalDate day, String extension)
	{
		return root().resolve(String.format("%04d/%02d/%02d", day.getYear(), day.getMonthValue(), day.getDayOfMonth()) + extension);
	}

	private static LocalDate day(long timestamp)
	{
		return Instant.ofEpochMilli(timestamp).atZone(ZoneOffset.UTC).toLocalDate();
	}

	/**
	 * The day of a metrics file from its {@code YYYY/MM/DD.*} location, or null if it is not one.
	 */
	private static LocalDate dayOf(Path file)
	{
		try
		{
			String name = file.getFileName().toString();
			Path month = file.getParent();
			Path year = month.getParent();
			return LocalDate.of(
				Integer.parseInt(year.getFileName().toString()),
				Integer.parseInt(month.getFileName().toString()),
				Integer.parseInt(name.substring(0, 2)));
		}
		catch(Exception e)
		{
			return null;
		}
	}
}
