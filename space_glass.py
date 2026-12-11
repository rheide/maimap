"""Offline resolver for the layered Space Glass assets shipped with Galacticraft 1.12."""
from native_assets import rotate

PREFIX = 'galacticraftcore:space_glass_'
# Horizontal bits follow east, west, south, north. Find the model's rotation
# from its authored N-S, N-E, N-S-E and N-S-E-W connections.
DIRECTIONS = (8,1,4,2)


def rotate_mask(mask, turns):
    return sum(DIRECTIONS[(i+turns)%4] for i,b in enumerate(DIRECTIONS) if mask&b)


def variants_for(assets, name):
    path = name.replace(':','/blockstates/')
    doc = assets.read_json(f'assets/{path}.json')
    choices = doc.get('variants',{})
    models = choices.get('modeltype',{})
    textures = tuple(sorted(doc.get('defaults',{}).get('textures',{}).items()))
    if 'standard' not in models:
        return {}

    def quads(key, layer):
        custom = models[key]['custom']
        ref = custom[layer].partition('#')[2]
        entry = choices[ref][0]
        return assets.resolve(name,0,entry['model'],textures)[1] if ref!='none' else []

    baked = {}
    for mask in range(16):
        # A single connection uses the same straight pane as a full run.
        axis = (mask|((mask&5)<<1)|((mask&10)>>1)) if mask.bit_count()==1 else mask
        kind, turns = next(((key,turn) for key,authored in [('standard',12),('corner',9),('joint',13),('joinx',15)]
                            for turn in range(4) if rotate_mask(authored,turn)==(axis or 12)),('standard',0))
        for frame in range(4):
            key = kind
            if frame in (1,2):
                key = 'standards1' if kind=='standard' else kind+'_s'
            elif frame==3:
                key = 'standards2a' if kind=='standard' else kind+'_s2'
            if key not in models:
                key = kind
            layers = []
            # The authored bottom frame also supplies the reflected top-only shape.
            for layer in ('Solid','Translucent'):
                for side,tex,points,uv in quads(key,layer):
                    pts = [rotate([p*16 for p in pt],'y',-90*turns,[8]*3) for pt in points]
                    if frame==2:
                        pts = [[x,16-y,z] for x,y,z in pts]
                    layers.append([side,tex,[[round(p/16,5) for p in pt] for pt in pts],uv,layer=='Translucent'])
            baked[mask|(frame<<4)] = layers
    return baked
