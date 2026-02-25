package uniqorn.git;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import aeonics.entity.Storage;
import aeonics.util.Tuples.Tuple;

/**
 * Represents higher order operations.
 *
 * <ul>
 *   <li><b>init</b>: create a new bare repository with an initial commit</li>
 *   <li><b>refs</b>: returns current refs</li>
 *   <li><b>push</b>: the client pushes data to us</li>
 *   <li><b>pull</b>: the client requests data from us</li>
 * </ul>
 */
public class Operations
{
	/**
	 * Initializes a new bare Git repository
	 * 
	 * @param store the storage backend
	 * @param path the root path of the bare Git repository
	 */
	public static void init(Storage.Type store, String path)
	{
		path = Storage.normalize(path);
		synchronized( store )
		{
			path = Storage.normalize(path);
			if( store.containsEntry(path + "/HEAD") )
				throw new IllegalStateException("Repository already initialized");
			
			store.put(path + "/HEAD", "ref: refs/heads/main\n");
			store.put(path + "/config", "[core]\n"
				+ "\trepositoryformatversion = 0\n"
				+ "\tfilemode = true\n"
				+ "\tbare = true\n");
			store.put(path + "/refs/heads/main", "0000000000000000000000000000000000000000");
			
			Bare.commit(store, path, Bare.object(store, path, "tree", new byte[0]), "System", "Initialize repository", "main");
			
			String welcome = "```\r\n"
					+ "888     888 888b    888 8888888 .d88888b.   .d88888b.  8888888b.  888b    888 \r\n"
					+ "888     888 8888b   888   888  d88P\" \"Y88b d88P\" \"Y88b 888   Y88b 8888b   888 \r\n"
					+ "888     888 88888b  888   888  888     888 888     888 888    888 88888b  888 \r\n"
					+ "888     888 888Y88b 888   888  888     888 888     888 888   d88P 888Y88b 888 \r\n"
					+ "888     888 888 Y88b888   888  888     888 888     888 8888888P\"  888 Y88b888 \r\n"
					+ "888     888 888  Y88888   888  888 Y8b 888 888     888 888 T88b   888  Y88888 \r\n"
					+ "Y88b. .d88P 888   Y8888   888  Y88b.Y8b88P Y88b. .d88P 888  T88b  888   Y8888 \r\n"
					+ " \"Y88888P\"  888    Y888 8888888 \"Y888888\"   \"Y88888P\"  888   T88b 888    Y888 \r\n"
					+ "                                      Y8b                                     \r\n"
					+ "```\r\n"
					+ "\r\n"
					+ "# Uniqorn Git Integration\r\n"
					+ "\r\n"
					+ "This repository is a **bare Git repository** managed by the Uniqorn server.\r\n"
					+ "Push Java source files here and they are instantly compiled and deployed as live REST endpoints.\r\n"
					+ "When you push Java source files here, they are **automatically compiled and published as live REST endpoints** — no extra build steps required.\r\n"
					+ "\r\n"
					+ "## How It Works\r\n"
					+ "\r\n"
					+ "1. On `git push`, the server scans incoming changes.\r\n"
					+ "2. Valid Java files are compiled.\r\n"
					+ "3. Compiled code is deployed as a REST API endpoint within seconds.\r\n"
					+ "\r\n"
					+ "## Rules for File Structure\r\n"
					+ "\r\n"
					+ "- **Java sources must be in**: `/src/[workspace]/[name].java`\r\n"
					+ "- `[workspace]` — acts as the workspace name and **URL prefix** for the endpoint. It cannot contain special characters or subfolders.\r\n"
					+ "- `[name].java` — any valid Java file name containing the API implementation. The file name is unrelated to the endpoint URL.\r\n"
					+ "- Files outside `src/` or non-`.java` files are allowed but **will not be published**.\r\n"
					+ "\r\n"
					+ "## Notes\r\n"
					+ "\r\n"
					+ "- Any updates to a Java file will trigger a recompile and redeploy on push.\r\n"
					+ "- Deleting a Java file will unpublish the endpoint.\r\n"
					+ "- Status and compilation errors will be reported at each push.\r\n"
					+ "";
			Bare.createFile("README.md", welcome.getBytes(StandardCharsets.ISO_8859_1));
		}
	}
	
	/**
	 * Returns the branches, tags and HEAD refs.
	 * 
	 * @param store the storage backend
	 * @param path the root path of the bare Git repository
	 * @return branches, tags and HEAD refs
	 */
	public static Map<String, String> refs(Storage.Type store, String path)
	{
		path = Storage.normalize(path);
		synchronized(store)
		{
			Map<String, String> refs = new HashMap<>();
			path = Storage.normalize(path);
			
			for( String file : store.list(path + "/refs/") )
				refs.put(file.substring(path.length()+1), store.getString(file).trim());
			
			String head = store.getString(path + "/HEAD");
			if( head == null || !head.startsWith("ref: "))
				throw new IllegalStateException("HEAD is not a symbolic ref: " + head);
			
			refs.put("HEAD", store.getString(path + "/refs/heads/" + head.split("/")[2].trim()).trim());
			
			return refs;
		}
	}
	
	/**
	 * Pushes refs and objects to the bare Git repository.
	 *
	 * @param store the storage backend
	 * @param root the root path of the bare Git repository
	 * @param refs the refs to update (ref name -> Tuple(oldSha, newSha))
	 * @param objects the list of Git objects (type, unwrapped content)
	 */
	public static void push(Storage.Type store, String root, Map<String, Tuple<String, String>> refs, List<Tuple<String, byte[]>> objects)
	{
		synchronized (store)
		{
			// Defensive pass: validate all ref updates before writing anything
			for( Map.Entry<String, Tuple<String, String>> entry : refs.entrySet() )
			{
				String ref = Storage.normalize(entry.getKey());
				if( !ref.matches("refs/(heads|tags)/[A-Za-z0-9._-]+") )
					throw new IllegalArgumentException("Invalid ref name: " + ref);

				String oldSha = entry.getValue().a;
				String newSha = entry.getValue().b;

				// Deletion case: skip validation
				if( "0000000000000000000000000000000000000000".equals(newSha) ) continue;

				// Validate new SHA format
				if( !newSha.matches("[a-f0-9]{40}") )
					throw new IllegalArgumentException("Invalid SHA: " + newSha);

				String path = root + "/" + ref;
				if( store.containsEntry(path) )
				{
					String current = store.getString(path).trim();
					if( !current.equals(oldSha) )
						throw new IllegalStateException("Version mismatch. Pull for updates first");
				}
				
				if( !Bare.isAncestor(store, root, oldSha, newSha, objects) )
					throw new IllegalStateException("Non-fast-forward update is not allowed for ref: " + ref + ". Previous sha: " + oldSha + " Next sha: " + newSha);
			}
			
			// Defensive pass: validate all object constraints before writing
			for( Tuple<String, byte[]> obj : objects )
			{
				switch(obj.a)
				{
					case "commit":
					{
						String text = new String(obj.b, StandardCharsets.UTF_8);
						if (!text.startsWith("tree ")) throw new IllegalArgumentException("Invalid commit: missing tree");
						if (!text.contains("\nauthor ")) throw new IllegalArgumentException("Invalid commit: missing author");
						if (!text.contains("\ncommitter ")) throw new IllegalArgumentException("Invalid commit: missing committer");
						if (!text.contains("\n\n")) throw new IllegalArgumentException("Invalid commit: missing message separator");
						break;
					}
					case "tree":
					{
						Bare.decodeTree(obj.b);
						break;
					}
					case "tag":
					{
						String text = new String(obj.b, StandardCharsets.UTF_8);
						if (!text.startsWith("object ")) throw new IllegalArgumentException("Invalid tag: missing object line");
						if (!text.contains("\ntype ")) throw new IllegalArgumentException("Invalid tag: missing type line");
						if (!text.contains("\ntagger ")) throw new IllegalArgumentException("Invalid tag: missing tagger");
						if (!text.contains("\n\n")) throw new IllegalArgumentException("Invalid tag: missing message separator");
						break;
					}
					default: break;
				}
			}
			
			// Write all objects
			Set<String> written = new HashSet<>();
			for( Tuple<String, byte[]> obj : objects )
				written.add(Bare.object(store, root, obj.a, obj.b));
			
			// Apply ref updates
			for( Map.Entry<String, Tuple<String, String>> entry : refs.entrySet() )
			{
				String ref = Storage.normalize(entry.getKey());
				String newSha = entry.getValue().b;
				String path = root + "/" + ref;

				if( "0000000000000000000000000000000000000000".equals(newSha) )
				{
					store.remove(path);
					continue;
				}

				// Refuse to update to unknown object
				if( !written.contains(newSha) && !store.containsEntry(Bare.sha2path(root, newSha)))
					throw new IllegalArgumentException("Missing object: " + newSha);

				store.put(path, newSha);
			}
		}
	}
	
	/**
	 * Minimal set = reachable(wants) minus reachable(haves).
	 * firstCommon = first commit encountered on any wants-path that belongs to the have-commit closure.
	 * - Treat only commits (and peeled tag targets) as frontier markers.
	 * - Include tag objects requested, but do not cross into targets that are already in the frontier.
	 * - Include all tree/subtree/blob objects for any included commit’s tree, unless already in have-object closure.
	 */
	public static Tuple<String, List<Tuple<String, byte[]>>> pull(Storage.Type store, String root, Set<String> wants, Set<String> haves)
	{
		for( String s : wants )
			if( !s.matches("[a-f0-9]{40}") )
				throw new IllegalArgumentException("Invalid SHA: " + s);
		for( String s : haves )
			if( !s.matches("[a-f0-9]{40}") )
				throw new IllegalArgumentException("Invalid SHA: " + s);

		Set<String> ancestors = new HashSet<>();
		Map<String, Tuple<String, byte[]>> delta = new HashMap<>();
		String ack = null;
		synchronized (store)
		{
			// retain only haves that point to commits
			haves.removeIf((sha) -> {
				Tuple<String, byte[]> object = Bare.object(store, root, sha);
				return object == null || !object.a.equals("commit");
			});
			
			// find ancestors of haves
			Deque<String> work = new ArrayDeque<>(haves);
			while( !work.isEmpty() )
			{
				String sha = work.pop();
				if( ancestors.contains(sha) ) continue;
				
				Tuple<String, byte[]> object = Bare.object(store, root, sha);
				if( object == null || !"commit".equals(object.a) ) continue;
				
				for (String line : new String(object.b, StandardCharsets.ISO_8859_1).split("\n"))
				{
					if( line.startsWith("parent ") && line.length() >= 47 )
					{
						String parent = line.substring(7, 47);
						if( ancestors.add(parent) ) work.push(parent);
					}
					else if( line.isEmpty() )
						break;
				}
			}
			
			// add everything from the want until the first found have (if any)
			work = new ArrayDeque<>(wants);
			while( !work.isEmpty() )
			{
				String sha = work.pop();
				if( delta.containsKey(sha) ) continue;
				if( haves.contains(sha) ) { ack = sha; continue; }
				if( ancestors.contains(sha) ) continue;
				
				Tuple<String, byte[]> object = Bare.object(store, root, sha);
				if( object == null ) throw new IllegalArgumentException("Unknown requested object");
				
				switch(object.a)
				{
					case "tag":
					{
						String data = new String(object.b, StandardCharsets.ISO_8859_1);
						for( String line : data.split("\n") )
						{
							if( line.startsWith("object ") && line.length() >= 47 )
							{
								work.push(line.substring(7, 47));
								break;
							}
						}
						break;
					}
					case "commit":
					{
						// in case of branch that is merged, we can skip haves
						// so we need to check if this commit is an ancestor of any have
						
						String data = new String(object.b, StandardCharsets.ISO_8859_1);
						for (String line : data.split("\n"))
						{
							if( line.startsWith("parent ") && line.length() >= 47 )
								work.push(line.substring(7, 47));
							else if (line.startsWith("tree ") && line.length() >= 45)
								work.push(line.substring(5, 45));
						}
						break;
					}
					case "tree":
					{
						for( int i = 0; i < object.b.length; )
						{
							while( i < object.b.length && object.b[i] != ' ') i++; 
							if( i >= object.b.length ) break; 
							i++;
							while( i < object.b.length && object.b[i] != 0) i++;
							if( i >= object.b.length ) break; 
							i++;
							if( i + 20 > object.b.length) break;
							
							work.addLast(Bare.sha2hex(object.b, i));
							i += 20;
						}
						break;
					}
					case "blob":
					{
						break; // nothing to explore
					}
				}
				
				// add to the result
				delta.put(sha, object);
			}
		}
		
		return Tuple.of(ack, new ArrayList<>(delta.values()));
	}

}
