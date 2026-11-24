// the app is registered as a public client of the RP; redirect_uri is looked up server-side from this client_id
export const CLIENT_ID = "f8f9c518ce8bf1eda6a38c4ee4ebf123528b9fd7a1a1ca6243b602e40e4b90af";

function base64url(buffer)
{
	const bytes = new Uint8Array(buffer);
	let str = '';
	for( let i = 0; i < bytes.length; i++ ) str += String.fromCharCode(bytes[i]);
	return btoa(str).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function randomToken()
{
	const bytes = new Uint8Array(32);
	crypto.getRandomValues(bytes);
	return base64url(bytes.buffer);
}

async function challengeOf(verifier)
{
	const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier));
	return base64url(digest);
}

async function redirect(loginRedirect, link)
{
	var verifier = randomToken();
	var state = randomToken();
	sessionStorage.setItem('pkce_verifier', verifier);
	sessionStorage.setItem('pkce_state', state);

	var challenge = await challengeOf(verifier);
	var sep = loginRedirect.indexOf('?') < 0 ? '?' : '&';
	location.href = loginRedirect + sep
		+ 'client_id=' + encodeURIComponent(CLIENT_ID)
		+ '&code_challenge=' + encodeURIComponent(challenge)
		+ '&code_challenge_method=S256'
		+ '&state=' + encodeURIComponent(state)
		+ (link ? '&link=' + encodeURIComponent(link) : '');
}

/**
 * Starts the PKCE sign-in at a provider login url. The returned code is exchanged by the login page for a token,
 * kept in localStorage when remembered, in sessionStorage otherwise.
 */
export async function startLogin(loginRedirect, remember)
{
	sessionStorage.setItem('remember', remember ? 'true' : 'false');
	sessionStorage.removeItem('pkce_link');
	await redirect(loginRedirect, null);
}

/**
 * Starts the same PKCE sign-in, bound to the current user by a ticket from /api/security/me/link. The ticket only
 * holds for the session that asked for it: the returned code is exchanged with the current token, which stays in
 * use, and the panel comes back to the profile page.
 */
export async function startLink(loginRedirect, ticket)
{
	sessionStorage.setItem('pkce_link', 'true');
	await redirect(loginRedirect, ticket);
}
